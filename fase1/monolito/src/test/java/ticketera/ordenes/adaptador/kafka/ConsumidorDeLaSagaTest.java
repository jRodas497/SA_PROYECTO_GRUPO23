package ticketera.ordenes.adaptador.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RecordDeserializationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.plataforma.idempotencia.EventoEnProcesoException;
import ticketera.plataforma.observabilidad.Correlacion;

/** ConsumidorDeLaSagaTest verifica cuándo se confirma un offset: solo después de atender el evento */
class ConsumidorDeLaSagaTest {

    private static final TopicPartition APROBADOS = new TopicPartition("pago-aprobado", 0);

    private final MockConsumer<String, Object> kafka = new MockConsumer<>("earliest");
    private final List<String> atendidos = new ArrayList<>();
    private final Set<String> yaProcesados = new HashSet<>();
    private int fallasPendientes;
    private boolean enProceso;

    /** deduplicador hace lo mismo que ConsumidorIdempotente con Redis: no repite un eventId ya procesado */
    private final ConsumidorDeLaSaga.Deduplicador deduplicador = (consumidor, eventId, efecto) -> {
        if (enProceso) {
            throw new EventoEnProcesoException(consumidor, eventId);
        }
        if (yaProcesados.contains(eventId)) {
            return;
        }
        efecto.run();
        yaProcesados.add(eventId);
    };

    private final ConsumidorDeLaSaga consumidor = new ConsumidorDeLaSaga(() -> kafka, (topico, valor) -> {
        if (fallasPendientes > 0) {
            fallasPendientes--;
            throw new IllegalStateException("Inventario no responde");
        }
        atendidos.add(valor.get("ordenId") + " " + Correlacion.actual());
        return "COMPLETADA";
    }, deduplicador, Duration.ofMillis(10), Duration.ZERO);

    @BeforeEach
    void asignar() {
        kafka.assign(List.of(APROBADOS));
        kafka.updateBeginningOffsets(Map.of(APROBADOS, 0L));
    }

    private ConsumerRecord<String, Object> mensaje(long offset, String eventId, UUID ordenId) {
        GenericRecord valor = EventosDeLaSagaTest.registro("PagoAprobado", ordenId, UUID.randomUUID());
        ConsumerRecord<String, Object> r = new ConsumerRecord<>(APROBADOS.topic(), 0, offset, "clave", valor);
        r.headers().add("eventId", eventId.getBytes(StandardCharsets.UTF_8));
        r.headers().add(Correlacion.CABECERA, ("compra-" + offset).getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private Long confirmado() {
        OffsetAndMetadata offset = kafka.committed(Set.of(APROBADOS)).get(APROBADOS);
        return offset == null ? null : offset.offset();
    }

    /** atiendeEnOrdenYConfirmaDespues verifica el offset y que la correlación del header llega al trabajo */
    @Test
    void atiendeEnOrdenYConfirmaDespues() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        kafka.addRecord(mensaje(0, "e-0", a));
        kafka.addRecord(mensaje(1, "e-1", b));

        consumidor.procesarLote(kafka);

        assertEquals(List.of(a + " compra-0", b + " compra-1"), atendidos);
        assertEquals(2L, confirmado());
    }

    /** siFallaNoConfirmaYVuelveALeerElMismoEvento verifica la entrega al menos una vez */
    @Test
    void siFallaNoConfirmaYVuelveALeerElMismoEvento() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        kafka.addRecord(mensaje(0, "e-0", a));
        kafka.addRecord(mensaje(1, "e-1", b));
        fallasPendientes = 1;

        consumidor.procesarLote(kafka);

        assertEquals(List.of(), atendidos, "el segundo no se atiende antes que el primero");
        assertEquals(null, confirmado());
        assertEquals(0L, kafka.position(APROBADOS), "vuelve al evento que falló");

        kafka.addRecord(mensaje(0, "e-0", a));
        kafka.addRecord(mensaje(1, "e-1", b));
        consumidor.procesarLote(kafka);

        assertEquals(2, atendidos.size());
        assertEquals(2L, confirmado());
    }

    /** unEventoRepetidoNoSeAtiendeDosVeces verifica la deduplicación por eventId */
    @Test
    void unEventoRepetidoNoSeAtiendeDosVeces() {
        UUID a = UUID.randomUUID();
        kafka.addRecord(mensaje(0, "e-0", a));
        kafka.addRecord(mensaje(1, "e-0", a));

        consumidor.procesarLote(kafka);

        assertEquals(1, atendidos.size());
        assertEquals(2L, confirmado(), "el duplicado también se confirma");
    }

    /** siOtroHiloLoEstaProcesandoSeReintentaDespues verifica EventoEnProcesoException */
    @Test
    void siOtroHiloLoEstaProcesandoSeReintentaDespues() {
        kafka.addRecord(mensaje(0, "e-0", UUID.randomUUID()));
        enProceso = true;

        consumidor.procesarLote(kafka);

        assertEquals(null, confirmado());
        assertEquals(0L, kafka.position(APROBADOS));
    }

    /** unMensajeQueNoSeDeserializaSeSaltaParaNoBloquearLaParticion verifica el mensaje venenoso */
    @Test
    void unMensajeQueNoSeDeserializaSeSaltaParaNoBloquearLaParticion() {
        kafka.setPollException(new RecordDeserializationException(APROBADOS, 0, "esquema desconocido", null));

        consumidor.procesarLote(kafka);

        assertEquals(1L, kafka.position(APROBADOS));
        assertTrue(atendidos.isEmpty());
    }
}
