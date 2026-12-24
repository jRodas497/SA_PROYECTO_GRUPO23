package ticketera.plataforma.observabilidad;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonWriter;

/** CamposDeTrazaEnLogsTest comprueba los campos que el personalizador agrega a una línea JSON */
class CamposDeTrazaEnLogsTest {

    private final TrazasDePrueba trazas = new TrazasDePrueba();
    private final JsonWriter<ILoggingEvent> escritor = JsonWriter.of(new CamposDeTrazaEnLogs()::customize);

    /** cerrar cierra el SDK */
    @AfterEach
    void cerrar() {
        trazas.close();
    }

    /** conSpanActivoEscribeSusIds verifica trace_id y span_id del span que está activo al registrar */
    @Test
    void conSpanActivoEscribeSusIds() {
        Span span = trazas.sdk().getTracer("prueba").spanBuilder("operacion").startSpan();
        String linea;
        try (Scope ambito = span.makeCurrent()) {
            linea = escritor.writeToString(new LoggingEvent());
        } finally {
            span.end();
        }

        assertThat(linea).isEqualTo("{\"trace_id\":\"" + span.getSpanContext().getTraceId()
                + "\",\"span_id\":\"" + span.getSpanContext().getSpanId() + "\"}");
    }

    /** sinSpanNoAgregaNada verifica que un log fuera de una traza no lleva ids vacíos ni inventados */
    @Test
    void sinSpanNoAgregaNada() {
        assertThat(escritor.writeToString(new LoggingEvent())).isEqualTo("{}");
    }
}
