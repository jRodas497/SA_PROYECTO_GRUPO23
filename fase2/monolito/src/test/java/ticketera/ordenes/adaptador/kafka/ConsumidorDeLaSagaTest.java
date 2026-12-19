package ticketera.ordenes.adaptador.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RecordDeserializationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;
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
    }, deduplicador, Duration.ofMillis(10), Duration.ZERO, Duration.ofSeconds(60), Clock.systemUTC(),
            new SimpleMeterRegistry());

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

    /** sinRespuestaDeInventarioElOffsetSeConfirmaYLaOrdenQuedaEnConfirmando verifica el evento dado por atendido */
    @Test
    void sinRespuestaDeInventarioElOffsetSeConfirmaYLaOrdenQuedaEnConfirmando() {
        SagaDeUnaOrden saga = new SagaDeUnaOrden();
        saga.inventarioFalla = new ResultadoSinConfirmar("Inventario no respondió", null);
        ConsumidorDeLaSaga conSaga = consumidorCon(saga);
        kafka.addRecord(mensaje(0, "e-0", saga.orden.ordenId()));

        conSaga.procesarLote(kafka);

        assertEquals(1L, confirmado(), "el evento se dio por atendido, la recuperación termina el paso");
        assertEquals(1L, kafka.position(APROBADOS));
        assertEquals(EstadoOrden.CONFIRMANDO_ASIENTO, saga.estado());
    }

    /** unaFallaDistintaDeSinRespuestaNoConfirmaYVuelveALeerElEvento verifica que el resto de las fallas se reintentan */
    @Test
    void unaFallaDistintaDeSinRespuestaNoConfirmaYVuelveALeerElEvento() {
        SagaDeUnaOrden saga = new SagaDeUnaOrden();
        saga.inventarioFalla = new IllegalStateException("Inventario devolvió algo inesperado");
        ConsumidorDeLaSaga conSaga = consumidorCon(saga);
        kafka.addRecord(mensaje(0, "e-0", saga.orden.ordenId()));

        conSaga.procesarLote(kafka);

        assertEquals(null, confirmado());
        assertEquals(0L, kafka.position(APROBADOS), "vuelve al evento que falló");
    }

    /** consumidorCon arma un consumidor que atiende los eventos con el orquestador real sobre la orden de la prueba */
    private ConsumidorDeLaSaga consumidorCon(SagaDeUnaOrden saga) {
        EventosDeLaSaga eventos = EventosDeLaSaga.de(saga.orquestador);
        return new ConsumidorDeLaSaga(() -> kafka,
                (topico, valor) -> eventos.atender(topico, valor).map(Enum::name).orElse("SIN_ORDEN"),
                deduplicador, Duration.ofMillis(10), Duration.ZERO, Duration.ofSeconds(60), Clock.systemUTC(),
                new SimpleMeterRegistry());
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

    /**
     * SagaDeUnaOrden guarda una sola orden PENDIENTE_PAGO en memoria y arma el orquestador real con un Inventario que
     * falla con lo que indique la prueba
     */
    private static final class SagaDeUnaOrden {
        private static final Instant AHORA = Instant.parse("2026-12-16T20:00:00Z");

        private final Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1",
                "evento-1", "A-1-1", new Dinero("GTQ", 45_000), AHORA.plusSeconds(540), AHORA.minusSeconds(60));
        private final AtomicReference<Orden> guardada = new AtomicReference<>(orden);
        private RuntimeException inventarioFalla;

        private final OrquestadorDeCompra orquestador = new OrquestadorDeCompra(repositorio(), inventario(),
                new CobrosDePagos() {
                    @Override
                    public void cobrar(Orden orden) {
                    }

                    @Override
                    public void revertir(UUID ordenId) {
                    }
                }, new BoletosDeNotificaciones() {
                    @Override
                    public String emitir(Orden orden) {
                        return "boleto-1";
                    }

                    @Override
                    public Optional<String> codigoQr(UUID ordenId) {
                        return Optional.empty();
                    }
                }, Clock.fixed(AHORA, ZoneOffset.UTC));

        /** estado devuelve el estado guardado de la orden */
        EstadoOrden estado() {
            return guardada.get().estado();
        }

        /** inventario arma el puerto cuyo confirmar y liberar fallan con inventarioFalla, si la prueba la fijó */
        private ReservasDeInventario inventario() {
            return new ReservasDeInventario() {
                @Override
                public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
                    if (inventarioFalla != null) {
                        throw inventarioFalla;
                    }
                    return Confirmacion.CONFIRMADA;
                }

                @Override
                public void liberar(UUID reservaId) {
                    if (inventarioFalla != null) {
                        throw inventarioFalla;
                    }
                }
            };
        }

        /** repositorio arma el puerto sobre la única orden: solo busca y transiciona, lo demás no lo usa la prueba */
        private RepositorioOrdenes repositorio() {
            return new RepositorioOrdenes() {
                @Override
                public boolean insertarSiNoExiste(Orden nueva) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Optional<Orden> buscar(UUID ordenId) {
                    return Optional.of(guardada.get()).filter(o -> o.ordenId().equals(ordenId));
                }

                @Override
                public Optional<Orden> buscarPorReserva(UUID reservaId) {
                    return Optional.of(guardada.get()).filter(o -> o.reservaId().equals(reservaId));
                }

                @Override
                public boolean transicionar(UUID ordenId, EstadoOrden desde, EstadoOrden hacia, String motivo,
                        Instant ahora) {
                    Orden actual = guardada.get();
                    if (actual.estado() != desde) {
                        return false;
                    }
                    guardada.set(actual.pasarA(hacia));
                    return true;
                }

                @Override
                public boolean completar(UUID ordenId, String boletoId, Instant ahora) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void marcarCobroSolicitado(UUID ordenId, Instant ahora) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public List<Orden> sinCobroSolicitado(Instant ahora, int limite) {
                    return List.of();
                }

                @Override
                public List<Orden> detenidas(Instant sinCambiosDesde, int limite, Set<EstadoOrden> estados) {
                    return List.of();
                }

                @Override
                public List<Orden> conLiberacionPendiente(Instant sinCambiosDesde, int limite) {
                    return List.of();
                }

                @Override
                public boolean terminarLiberacion(UUID ordenId, Instant ahora) {
                    return true;
                }

                @Override
                public Optional<String> correlacion(UUID ordenId) {
                    return Optional.empty();
                }
            };
        }
    }
}
