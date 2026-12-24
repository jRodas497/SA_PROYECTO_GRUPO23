package ticketera.plataforma.observabilidad;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * CollectorSinRespuestaTest comprueba que un collector que acepta la conexión pero nunca contesta no frena el trabajo:
 * los spans se terminan sin esperar y el apagado no pasa del plazo del exportador
 */
class CollectorSinRespuestaTest {

    /** PROPIEDADES son las que la prueba fija en el sistema y luego borra */
    private static final List<String> PROPIEDADES = List.of(
            "otel.exporter.otlp.endpoint", "otel.exporter.otlp.timeout", "otel.bsp.schedule.delay");

    /** limpiar borra las propiedades para no afectar a otras pruebas */
    @AfterEach
    void limpiar() {
        PROPIEDADES.forEach(System::clearProperty);
    }

    /** losSpansNoEsperanAlCollector verifica tiempos con un puerto que escucha y no responde */
    @Test
    void losSpansNoEsperanAlCollector() throws IOException {
        try (ServerSocket mudo = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            System.setProperty("otel.exporter.otlp.endpoint", "http://127.0.0.1:" + mudo.getLocalPort());
            System.setProperty("otel.exporter.otlp.timeout", "500");
            System.setProperty("otel.bsp.schedule.delay", "20");

            long inicio = System.nanoTime();
            OpenTelemetrySdk sdk = new ConfiguracionDeTrazas().openTelemetry();
            Tracer tracer = sdk.getTracer("prueba");
            for (int i = 0; i < 5_000; i++) {
                Span span = tracer.spanBuilder("operacion").startSpan();
                span.end();
            }
            Duration trabajo = Duration.ofNanos(System.nanoTime() - inicio);

            long antesDeCerrar = System.nanoTime();
            sdk.close();
            Duration apagado = Duration.ofNanos(System.nanoTime() - antesDeCerrar);

            assertTrue(trabajo.compareTo(Duration.ofSeconds(3)) < 0, "los spans tardaron " + trabajo);
            assertTrue(apagado.compareTo(Duration.ofSeconds(12)) < 0, "el apagado tardó " + apagado);
        }
    }
}
