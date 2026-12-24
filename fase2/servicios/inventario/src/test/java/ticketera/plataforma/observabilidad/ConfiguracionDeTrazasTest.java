package ticketera.plataforma.observabilidad;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ConfiguracionDeTrazasTest comprueba los valores por defecto y cuándo se apaga el exportador */
class ConfiguracionDeTrazasTest {

    /** losValoresPorDefectoSonLosDelServicio verifica servicio, muestreo parent-based al 100 % y solo trazas */
    @Test
    void losValoresPorDefectoSonLosDelServicio() {
        assertThat(ConfiguracionDeTrazas.valoresPorDefecto()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "otel.service.name", "inventario",
                "otel.traces.sampler", "parentbased_traceidratio",
                "otel.traces.sampler.arg", "1.0",
                "otel.metrics.exporter", "none",
                "otel.logs.exporter", "none"));
    }

    /** sinDestinoSeApagaElExportador verifica que sin endpoint no se intenta mandar a localhost */
    @Test
    void sinDestinoSeApagaElExportador() {
        assertThat(ConfiguracionDeTrazas.sinDestinoNoExporta(configuracion(Map.of())))
                .containsExactlyEntriesOf(Map.of("otel.traces.exporter", "none"));
    }

    /** conDestinoSeRespetaAunqueEsteMal verifica que un endpoint incorrecto se usa y su falla queda visible */
    @Test
    void conDestinoSeRespetaAunqueEsteMal() {
        assertThat(ConfiguracionDeTrazas.sinDestinoNoExporta(configuracion(
                Map.of("otel.exporter.otlp.endpoint", "http://collector-equivocado:4317")))).isEmpty();
        assertThat(ConfiguracionDeTrazas.sinDestinoNoExporta(configuracion(
                Map.of("otel.exporter.otlp.traces.endpoint", "http://otel-collector:4317")))).isEmpty();
    }

    /** unExportadorElegidoSeRespeta verifica que quien elige el exportador decide, aun sin endpoint */
    @Test
    void unExportadorElegidoSeRespeta() {
        assertThat(ConfiguracionDeTrazas.sinDestinoNoExporta(configuracion(
                Map.of("otel.traces.exporter", "logging")))).isEmpty();
    }

    /** configuracion arma las propiedades como las ve el SDK, con los valores por defecto debajo */
    private static DefaultConfigProperties configuracion(Map<String, String> explicitas) {
        Map<String, String> todas = new HashMap<>(ConfiguracionDeTrazas.valoresPorDefecto());
        todas.putAll(explicitas);
        return DefaultConfigProperties.createFromMap(todas);
    }
}
