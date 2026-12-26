package ticketera.plataforma.observabilidad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ConfiguracionDeTrazasTest comprueba los valores por defecto del monolito y cuándo se apaga el exportador */
class ConfiguracionDeTrazasTest {

    /** losValoresPorDefectoSonLosDelMonolito verifica servicio, muestreo parent-based al 100 % y solo trazas */
    @Test
    void losValoresPorDefectoSonLosDelMonolito() {
        assertEquals(Map.of(
                "otel.service.name", "monolito",
                "otel.traces.sampler", "parentbased_traceidratio",
                "otel.traces.sampler.arg", "1.0",
                "otel.metrics.exporter", "none",
                "otel.logs.exporter", "none"), ConfiguracionDeTrazas.valoresPorDefecto());
    }

    /** sinDestinoSeApagaElExportador verifica que sin endpoint no se intenta mandar a localhost */
    @Test
    void sinDestinoSeApagaElExportador() {
        assertEquals(Map.of("otel.traces.exporter", "none"),
                ConfiguracionDeTrazas.sinDestinoNoExporta(configuracion(Map.of())));
    }

    /** conDestinoSeRespeta verifica que el endpoint del collector se usa tal cual */
    @Test
    void conDestinoSeRespeta() {
        assertTrue(ConfiguracionDeTrazas.sinDestinoNoExporta(configuracion(
                Map.of("otel.exporter.otlp.endpoint", "http://otel-collector.observabilidad:4317"))).isEmpty());
    }

    /** configuracion arma las propiedades como las ve el SDK, con los valores por defecto debajo */
    private static DefaultConfigProperties configuracion(Map<String, String> explicitas) {
        Map<String, String> todas = new HashMap<>(ConfiguracionDeTrazas.valoresPorDefecto());
        todas.putAll(explicitas);
        return DefaultConfigProperties.createFromMap(todas);
    }
}
