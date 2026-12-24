package ticketera.plataforma.observabilidad;

import ch.qos.logback.classic.spi.ILoggingEvent;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.util.function.Function;
import org.springframework.boot.json.JsonWriter.Members;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * CamposDeTrazaEnLogs agrega trace_id y span_id del span activo a cada línea JSON, para saltar de un log a su traza en
 * Grafana. Se lee al escribir la línea, en el mismo hilo que registró el evento: el appender de consola es síncrono. Sin
 * span activo, los dos campos no aparecen. Se activa con logging.structured.json.customizer.
 */
public class CamposDeTrazaEnLogs implements StructuredLoggingJsonMembersCustomizer<ILoggingEvent> {

    /** customize agrega los dos campos solo cuando hay un span válido */
    @Override
    public void customize(Members<ILoggingEvent> campos) {
        campos.add("trace_id", () -> delSpanActivo(SpanContext::getTraceId)).whenNotNull();
        campos.add("span_id", () -> delSpanActivo(SpanContext::getSpanId)).whenNotNull();
    }

    /** delSpanActivo devuelve el dato pedido del span en curso, o null si no hay ninguno */
    private static String delSpanActivo(Function<SpanContext, String> dato) {
        SpanContext contexto = Span.current().getSpanContext();
        return contexto.isValid() ? dato.apply(contexto) : null;
    }
}
