package ticketera.ordenes.adaptador.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import ticketera.plataforma.configuracion.PropiedadesDelConsumidorDeLaSaga;
import ticketera.plataforma.outbox.PropiedadesDeEventos;

/** ConsumidorDeLaSagaConPresupuestoTest verifica con un reloj controlado cuándo se corta un lote y qué queda de él */
class ConsumidorDeLaSagaConPresupuestoTest {

    /** PRESUPUESTO es lo que puede tardar la atención de un lote antes de cortarlo */
    private static final Duration PRESUPUESTO = Duration.ofSeconds(60);

    /** PAUSA es la espera tras un evento fallido; si el lote se corta no debe esperarse */
    private static final Duration PAUSA = Duration.ofSeconds(3);

    /** PARTICIONES son tres, para que al cortar queden particiones que no se tocaron */
    private static final List<TopicPartition> PARTICIONES = List.of(
            new TopicPartition("pago-aprobado", 0),
            new TopicPartition("pago-aprobado", 1),
            new TopicPartition("pago-rechazado", 0));

    private final MockConsumer<String, Object> kafka = new MockConsumer<>("earliest");
    private final RelojManual reloj = new RelojManual();
    private final MeterRegistry registro = new SimpleMeterRegistry();
    private final List<String> atendidos = new ArrayList<>();
    private Duration cadaEvento = Duration.ofSeconds(40);
    private int fallaEnLaLlamada = -1;
    private int llamadas;

    private ConsumidorDeLaSaga consumidor = consumidorCon(PRESUPUESTO, registro);

    /** RelojManual es un reloj que solo avanza cuando la prueba lo indica */
    private static final class RelojManual extends Clock {
        private Instant ahora = Instant.parse("2026-12-17T10:00:00Z");

        /** avanzar mueve el reloj la duración indicada */
        void avanzar(Duration duracion) {
            ahora = ahora.plus(duracion);
        }

        /** getZone devuelve UTC */
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        /** withZone devuelve el mismo reloj, que no depende de la zona */
        @Override
        public Clock withZone(ZoneId zona) {
            return this;
        }

        /** instant devuelve el instante actual del reloj */
        @Override
        public Instant instant() {
            return ahora;
        }
    }

    /** consumidorCon arma el consumidor sobre el MockConsumer, cuyo trabajo avanza el reloj lo que dure cada evento */
    private ConsumidorDeLaSaga consumidorCon(Duration presupuesto, MeterRegistry medidor) {
        return new ConsumidorDeLaSaga(() -> kafka, (topico, valor) -> {
            llamadas++;
            reloj.avanzar(cadaEvento);
            if (llamadas == fallaEnLaLlamada) {
                throw new IllegalStateException("Inventario no responde");
            }
            atendidos.add(topico + " " + valor.get("ordenId"));
            return "COMPLETADA";
        }, (nombre, eventId, efecto) -> efecto.run(), Duration.ofMillis(10), PAUSA, presupuesto, reloj, medidor);
    }

    /** asignar asigna las tres particiones desde el offset cero */
    private void asignar() {
        kafka.assign(PARTICIONES);
        kafka.updateBeginningOffsets(Map.of(PARTICIONES.get(0), 0L, PARTICIONES.get(1), 0L,
                PARTICIONES.get(2), 0L));
    }

    /** cargar agrega a cada partición la cantidad de eventos indicada, desde el offset desde */
    private void cargar(int desde, int cantidad) {
        for (TopicPartition particion : PARTICIONES) {
            for (int offset = desde; offset < desde + cantidad; offset++) {
                kafka.addRecord(mensaje(particion, offset));
            }
        }
    }

    /** mensaje arma un evento de la partición con su eventId y su orden */
    private static ConsumerRecord<String, Object> mensaje(TopicPartition particion, long offset) {
        GenericRecord valor = EventosDeLaSagaTest.registro("PagoAprobado", UUID.randomUUID(), UUID.randomUUID());
        ConsumerRecord<String, Object> evento =
                new ConsumerRecord<>(particion.topic(), particion.partition(), offset, "clave", valor);
        evento.headers().add("eventId", (particion + "-" + offset).getBytes(StandardCharsets.UTF_8));
        return evento;
    }

    /** confirmado devuelve el offset confirmado de la partición, o null si no hay */
    private Long confirmado(TopicPartition particion) {
        OffsetAndMetadata offset = kafka.committed(Set.of(particion)).get(particion);
        return offset == null ? null : offset.offset();
    }

    /** duracion devuelve el timer con lo que tardó cada lote */
    private Timer duracion() {
        return registro.get(ConsumidorDeLaSaga.DURACION_DEL_LOTE).tag("name", "ordenes-saga").timer();
    }

    /** recortados lee los lotes recortados que publicó el consumidor */
    private double recortados() {
        return registro.get(ConsumidorDeLaSaga.LOTES_RECORTADOS).tag("name", "ordenes-saga").counter().count();
    }

    /** elLoteSeCortaEntreEventosYCadaParticionVuelveASuPrimerEventoSinAtender verifica offsets y posiciones */
    @Test
    void elLoteSeCortaEntreEventosYCadaParticionVuelveASuPrimerEventoSinAtender() {
        asignar();
        cargar(0, 2);
        long inicio = System.nanoTime();

        consumidor.procesarLote(kafka);

        assertEquals(2, atendidos.size(), "el tercer evento ya encuentra el presupuesto agotado");
        long confirmados = 0;
        long particionesSinTocar = 0;
        for (TopicPartition particion : PARTICIONES) {
            Long offset = confirmado(particion);
            long esperado = offset == null ? 0 : offset;
            assertEquals(esperado, kafka.position(particion), "posición de " + particion);
            confirmados += esperado;
            if (offset == null) {
                particionesSinTocar++;
            }
        }
        assertEquals(2, confirmados, "lo confirmado es exactamente lo atendido");
        assertTrue(particionesSinTocar >= 1, "al menos una partición no se tocó y vuelve a su offset cero");
        assertEquals(1.0, recortados());
        assertTrue(Duration.ofNanos(System.nanoTime() - inicio).compareTo(Duration.ofSeconds(1)) < 0,
                "cortar el lote no espera la pausa de un evento fallido");
    }

    /** elLoteSeCortaDespuesDeDosEventosYNoDespuesDeTres verifica que el corte cae entre eventos, no dentro de uno */
    @Test
    void elLoteSeCortaDespuesDeDosEventosYNoDespuesDeTres() {
        asignar();
        cargar(0, 2);

        consumidor.procesarLote(kafka);

        assertEquals(2, atendidos.size());
        assertEquals(2, llamadas);
        assertEquals(1, duracion().count());
        assertEquals(80.0, duracion().totalTime(TimeUnit.SECONDS));
    }

    /** despuesDeCortarElSiguientePollEntregaLoQueQuedoSinRepetirLoAtendido verifica el orden y los offsets finales */
    @Test
    void despuesDeCortarElSiguientePollEntregaLoQueQuedoSinRepetirLoAtendido() {
        asignar();
        cargar(0, 2);
        consumidor.procesarLote(kafka);
        List<String> primeros = List.copyOf(atendidos);
        cadaEvento = Duration.ofSeconds(1);
        for (TopicPartition particion : PARTICIONES) {
            for (long offset = kafka.position(particion); offset < 2; offset++) {
                kafka.addRecord(mensaje(particion, offset));
            }
        }

        consumidor.procesarLote(kafka);

        assertEquals(6, atendidos.size());
        assertEquals(primeros, atendidos.subList(0, 2));
        assertEquals(6, atendidos.stream().distinct().count(), "ningún evento se atendió dos veces");
        for (TopicPartition particion : PARTICIONES) {
            assertEquals(2L, confirmado(particion));
            assertEquals(2L, kafka.position(particion));
        }
    }

    /** unLoteQueCabeEnElPresupuestoSeAtiendeCompletoYNoCuentaComoRecortado verifica el caso normal */
    @Test
    void unLoteQueCabeEnElPresupuestoSeAtiendeCompletoYNoCuentaComoRecortado() {
        asignar();
        cadaEvento = Duration.ofSeconds(5);
        cargar(0, 2);

        consumidor.procesarLote(kafka);

        assertEquals(6, atendidos.size());
        for (TopicPartition particion : PARTICIONES) {
            assertEquals(2L, confirmado(particion));
        }
        assertEquals(0.0, recortados());
        assertEquals(1, duracion().count());
    }

    /** unPollSinEventosNoRegistraLoteNiRecorta verifica que los polls vacíos no ensucian las métricas */
    @Test
    void unPollSinEventosNoRegistraLoteNiRecorta() {
        asignar();

        consumidor.procesarLote(kafka);

        assertEquals(0, duracion().count());
        assertEquals(0.0, recortados());
    }

    /** siempreAtiendeAlMenosUnEventoAunqueElPresupuestoSeaCero verifica que el lote avanza */
    @Test
    void siempreAtiendeAlMenosUnEventoAunqueElPresupuestoSeaCero() {
        asignar();
        cargar(0, 2);
        consumidor = consumidorCon(Duration.ZERO, registro);

        consumidor.procesarLote(kafka);

        assertEquals(1, atendidos.size());
        assertEquals(1.0, recortados());
        long conOffset = PARTICIONES.stream().filter(particion -> confirmado(particion) != null).count();
        assertEquals(1, conOffset);
    }

    /** unEventoQueFallaConservaSuOffsetYElRestoDelLoteCortadoVuelveASuPrimerEvento verifica el seek de todos */
    @Test
    void unEventoQueFallaConservaSuOffsetYElRestoDelLoteCortadoVuelveASuPrimerEvento() {
        asignar();
        cargar(0, 2);
        cadaEvento = Duration.ofSeconds(100);
        fallaEnLaLlamada = 1;

        consumidor.procesarLote(kafka);

        assertEquals(0, atendidos.size());
        assertEquals(1, llamadas, "después del evento que falló y tardó el presupuesto no se atiende otro");
        for (TopicPartition particion : PARTICIONES) {
            assertEquals(0L, kafka.position(particion), "posición de " + particion);
            assertNull(confirmado(particion));
        }
        assertEquals(1.0, recortados());
    }

    /** laConfiguracionTomaLosEventosPorPollYElIntervaloDeLasPropiedades verifica que no quedan los de la librería */
    @Test
    void laConfiguracionTomaLosEventosPorPollYElIntervaloDeLasPropiedades() {
        PropiedadesDeEventos eventos = new PropiedadesDeEventos("127.0.0.1:1", "http://127.0.0.1:1",
                Duration.ofSeconds(1), 50, 20, Duration.ofSeconds(30), Duration.ofSeconds(5));
        PropiedadesDelConsumidorDeLaSaga propiedades = new PropiedadesDelConsumidorDeLaSaga(7,
                Duration.ofMinutes(10), Duration.ofSeconds(90));

        Map<String, Object> valores = ConsumidorDeLaSaga.configuracion(eventos, propiedades);

        assertEquals(7, valores.get(ConsumerConfig.MAX_POLL_RECORDS_CONFIG));
        assertEquals(600_000, valores.get(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG));
        assertEquals(false, valores.get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG));
    }

    /** lasSeriesSalenConLosNombresDePrometheus verifica el nombre de la duración, sus cubetas y los recortados */
    @Test
    void lasSeriesSalenConLosNombresDePrometheus() {
        PrometheusMeterRegistry prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        consumidor = consumidorCon(PRESUPUESTO, prometheus);
        asignar();
        cargar(0, 2);

        consumidor.procesarLote(kafka);

        String texto = prometheus.scrape();
        assertTrue(texto.contains("ticketera_saga_consumidor_lote_seconds_count{name=\"ordenes-saga\"} 1"), texto);
        assertTrue(texto.contains("ticketera_saga_consumidor_lote_seconds_bucket{name=\"ordenes-saga\",le=\"60.0\"}"),
                texto);
        assertTrue(texto.contains("ticketera_saga_consumidor_lote_seconds_bucket{name=\"ordenes-saga\",le=\"300.0\"}"),
                texto);
        assertTrue(texto.contains("ticketera_saga_consumidor_lotes_recortados_total{name=\"ordenes-saga\"} 1"), texto);
    }
}
