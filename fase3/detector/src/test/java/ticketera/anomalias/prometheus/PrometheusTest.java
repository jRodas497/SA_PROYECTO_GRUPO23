package ticketera.anomalias.prometheus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ticketera.anomalias.ServidorFalso;
import ticketera.anomalias.ServidorFalso.Respuesta;

class PrometheusTest {

    private static final Duration PLAZO = Duration.ofSeconds(2);

    @Test
    void leeUnValorPorServicioYDescartaLosQueNoSonNumeros() throws IOException {
        try (var falso = new ServidorFalso((linea, cuerpo) -> new Respuesta(200, """
                {"status":"success","data":{"resultType":"vector","result":[
                 {"metric":{"servicio":"pagos"},"value":[1.5,"0.25"]},
                 {"metric":{"servicio":"monolito"},"value":[1.5,"NaN"]},
                 {"metric":{"servicio":"inventario"},"value":[1.5,"+Inf"]}]}}"""))) {
            assertThat(new Prometheus(falso.url(), PLAZO).instante("up{a=\"b+c\"}")).isEqualTo(Map.of("pagos", 0.25));
            assertThat(falso.recibidas).containsExactly("POST /api/v1/query\nquery=up%7Ba%3D%22b%2Bc%22%7D");
        }
    }

    @Test
    void leeUnRango() throws IOException {
        try (var falso = new ServidorFalso((linea, cuerpo) -> new Respuesta(200, """
                {"status":"success","data":{"resultType":"matrix","result":[
                 {"metric":{"servicio":"pagos"},"values":[[10,"1"],[15,"NaN"],[20,"3"]]}]}}"""))) {
            assertThat(new Prometheus(falso.url(), PLAZO).rango("x", 10, 20, 5))
                    .isEqualTo(Map.of("pagos", Map.of(10L, 1.0, 20L, 3.0)));
        }
    }

    @Test
    void cualquierFallaEsNoDisponible() throws IOException {
        try (var falso = new ServidorFalso((linea, cuerpo) -> cuerpo.contains("mala")
                ? new Respuesta(400, "{\"status\":\"error\",\"error\":\"parse error\"}") : new Respuesta(502, "<html>"))) {
            var p = new Prometheus(falso.url(), PLAZO);
            assertThatThrownBy(() -> p.instante("mala")).isInstanceOf(Prometheus.NoDisponible.class).hasMessageContaining("parse error");
            assertThatThrownBy(() -> p.instante("otra")).isInstanceOf(Prometheus.NoDisponible.class);
        }
        assertThatThrownBy(() -> new Prometheus("http://127.0.0.1:1", PLAZO).instante("x"))
                .isInstanceOf(Prometheus.NoDisponible.class);
    }

    @Test
    void lasConsultasNoAceptanOtraCosaQueNombres() {
        assertThat(new Consultas("pagos|monolito", "1m").trafico()).isEqualTo("sum by (servicio) (rate("
                + "grpc_server_handled_total{servicio=~\"pagos|monolito\",grpc_service!~\"grpc[.].*\"}[1m]))");
        assertThatThrownBy(() -> new Consultas("pagos\"} or up", "1m")).isInstanceOf(IllegalArgumentException.class);
    }
}
