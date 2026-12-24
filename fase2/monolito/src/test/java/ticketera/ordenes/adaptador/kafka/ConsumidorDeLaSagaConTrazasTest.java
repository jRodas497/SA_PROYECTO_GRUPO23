package ticketera.ordenes.adaptador.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasDePrueba;

/** ConsumidorDeLaSagaConTrazasTest comprueba el span de consumo y que la correlación sigue igual que antes */
class ConsumidorDeLaSagaConTrazasTest {

    private static final TopicPartition APROBADOS = new TopicPartition("pago-aprobado", 0);

    private final TrazasDePrueba trazas = new TrazasDePrueba();
    private final MockConsumer<String, Object> kafka = new MockConsumer<>("earliest");
    private final List<String> vistos = new ArrayList<>();
    private boolean falla;

    private final ConsumidorDeLaSaga consumidor = new ConsumidorDeLaSaga(() -> kafka, (topico, valor) -> {
        if (falla) {
            throw new IllegalStateException("Inventario no responde");
        }
        vistos.add(Span.current().getSpanContext().getTraceId() + " " + Correlacion.actual());
        return "COMPLETADA";
    }, (nombre, eventId, efecto) -> efecto.run(), Duration.ofMillis(10), Duration.ZERO, Duration.ofSeconds(60),
            Clock.systemUTC(), new SimpleMeterRegistry(), trazas.sdk());

    /** asignar deja la partición lista para leer desde el principio */
    @BeforeEach
    void asignar() {
        kafka.assign(List.of(APROBADOS));
        kafka.updateBeginningOffsets(Map.of(APROBADOS, 0L));
    }

    /** cerrar cierra el SDK */
    @AfterEach
    void cerrar() {
        trazas.close();
    }

    /** elConsumoContinuaLaTrazaDelPublicador verifica padre, tipo, nombre y el trace_id activo mientras se atiende */
    @Test
    void elConsumoContinuaLaTrazaDelPublicador() {
        kafka.addRecord(mensaje(0, TrazasDePrueba.TRACEPARENT));

        consumidor.procesarLote(kafka);

        SpanData consumo = trazas.esperarTerminados(1).getFirst();
        assertEquals("process pago-aprobado", consumo.getName());
        assertEquals(SpanKind.CONSUMER, consumo.getKind());
        assertEquals(TrazasDePrueba.TRACE_ID, consumo.getTraceId());
        assertEquals(TrazasDePrueba.SPAN_PADRE, consumo.getParentSpanId());
        assertEquals(List.of(TrazasDePrueba.TRACE_ID + " compra-0"), vistos);
    }

    /** sinTraceparentElEventoSeAtiendeIgual verifica que un mensaje viejo empieza su propia traza */
    @Test
    void sinTraceparentElEventoSeAtiendeIgual() {
        kafka.addRecord(mensaje(0, null));

        consumidor.procesarLote(kafka);

        SpanData consumo = trazas.esperarTerminados(1).getFirst();
        assertFalse(consumo.getParentSpanContext().isValid());
        assertEquals(List.of(consumo.getTraceId() + " compra-0"), vistos);
    }

    /** unaFallaQuedaMarcadaEnElSpan verifica que el evento que se vuelve a leer deja el span con error */
    @Test
    void unaFallaQuedaMarcadaEnElSpan() {
        falla = true;
        kafka.addRecord(mensaje(0, TrazasDePrueba.TRACEPARENT));

        consumidor.procesarLote(kafka);

        assertEquals(StatusCode.ERROR, trazas.esperarTerminados(1).getFirst().getStatus().getStatusCode());
    }

    /** mensaje arma un PagoAprobado con eventId, correlación y, si se indica, traceparent */
    private static ConsumerRecord<String, Object> mensaje(long offset, String traceparent) {
        GenericRecord valor = EventosDeLaSagaTest.registro("PagoAprobado", UUID.randomUUID(), UUID.randomUUID());
        ConsumerRecord<String, Object> r = new ConsumerRecord<>(APROBADOS.topic(), 0, offset, "clave", valor);
        r.headers().add("eventId", ("e-" + offset).getBytes(StandardCharsets.UTF_8));
        r.headers().add(Correlacion.CABECERA, ("compra-" + offset).getBytes(StandardCharsets.UTF_8));
        if (traceparent != null) {
            r.headers().add("traceparent", traceparent.getBytes(StandardCharsets.UTF_8));
        }
        return r;
    }
}
