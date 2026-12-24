package ticketera.plataforma.observabilidad;

import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** TrazasDePrueba es un SDK de OpenTelemetry con propagación W3C que guarda en memoria cada span terminado */
public final class TrazasDePrueba implements AutoCloseable {

    /** TRACE_ID es el trace_id que trae la metadata de las llamadas de prueba */
    public static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    /** SPAN_PADRE es el span de quien llama, en otro servicio */
    public static final String SPAN_PADRE = "00f067aa0ba902b7";

    /** TRACEPARENT es la cabecera W3C con esos dos valores y la marca de muestreado */
    public static final String TRACEPARENT = "00-" + TRACE_ID + "-" + SPAN_PADRE + "-01";

    private final InMemorySpanExporter exportador = InMemorySpanExporter.create();

    private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder()
                    .addSpanProcessor(SimpleSpanProcessor.create(exportador))
                    .build())
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            .build();

    /** sdk devuelve el SDK que deben usar las piezas probadas */
    public OpenTelemetrySdk sdk() {
        return sdk;
    }

    /** terminados devuelve los spans cerrados hasta ahora, en el orden en que terminaron */
    public List<SpanData> terminados() {
        return exportador.getFinishedSpanItems();
    }

    /**
     * esperarTerminados espera hasta cinco segundos a que haya al menos esa cantidad de spans: el de servidor se cierra
     * en el hilo del servidor, un instante después de que el cliente recibe la respuesta
     */
    public List<SpanData> esperarTerminados(int cantidad) {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (exportador.getFinishedSpanItems().size() < cantidad && System.nanoTime() < limite) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException interrumpida) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrumpida);
            }
        }
        return terminados();
    }

    /** close cierra el SDK */
    @Override
    public void close() {
        sdk.close();
    }
}
