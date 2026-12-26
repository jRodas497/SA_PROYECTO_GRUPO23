package ticketera.plataforma.observabilidad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

/** TrazasW3CTest comprueba el traceparent que se guarda, se escribe en Kafka y se vuelve a leer */
class TrazasW3CTest {

    /** TRACEPARENT es un contexto W3C válido y muestreado */
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    /** sinSpanNoHayTraceparent verifica que fuera de una traza no se guarda ni se escribe nada */
    @Test
    void sinSpanNoHayTraceparent() {
        RecordHeaders headers = new RecordHeaders();

        TrazasW3C.escribir(headers);

        assertNull(TrazasW3C.traceparentActual());
        assertEquals(0, headers.toArray().length);
    }

    /** elTraceparentGuardadoVuelveAlMismoContexto verifica la ida y vuelta por la base y por los headers */
    @Test
    void elTraceparentGuardadoVuelveAlMismoContexto() {
        Context remoto = TrazasW3C.contextoDe(TRACEPARENT);
        RecordHeaders headers = new RecordHeaders();
        headers.add(TrazasW3C.CABECERA, "00-viejo".getBytes(StandardCharsets.UTF_8));

        try (Scope ambito = remoto.makeCurrent()) {
            assertEquals(TRACEPARENT, TrazasW3C.traceparentActual());
            TrazasW3C.escribir(headers);
        }

        assertEquals(1, headers.toArray().length);
        SpanContext leido = Span.fromContext(TrazasW3C.leer(headers)).getSpanContext();
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", leido.getTraceId());
        assertEquals("00f067aa0ba902b7", leido.getSpanId());
    }

    /** unValorInvalidoDaUnContextoSinPadre verifica que un traceparent dañado no rompe el envío ni la lectura */
    @Test
    void unValorInvalidoDaUnContextoSinPadre() {
        RecordHeaders headers = new RecordHeaders();
        headers.add(TrazasW3C.CABECERA, "no-es-un-traceparent".getBytes(StandardCharsets.UTF_8));

        assertFalse(Span.fromContext(TrazasW3C.leer(headers)).getSpanContext().isValid());
        assertFalse(Span.fromContext(TrazasW3C.contextoDe("basura")).getSpanContext().isValid());
        assertFalse(Span.fromContext(TrazasW3C.contextoDe(null)).getSpanContext().isValid());
        assertFalse(Span.fromContext(TrazasW3C.leer(new RecordHeaders())).getSpanContext().isValid());
    }
}
