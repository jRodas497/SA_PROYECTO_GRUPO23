package ticketera.anomalias.servicio;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;
import ticketera.anomalias.nucleo.LineaBase;
import ticketera.anomalias.nucleo.Modelo;
import ticketera.anomalias.nucleo.Parametros;
import ticketera.anomalias.nucleo.Series;
import ticketera.anomalias.prometheus.Prometheus;

class VigilanciaTest {

    /** Prometheus con los valores que ponga cada prueba, según la señal que reconoce en la consulta. */
    private static final class Falso extends Prometheus {
        final Map<String, Double> latencia = new HashMap<>();
        final Map<String, Double> errores = new HashMap<>();
        final Map<String, Double> trafico = new HashMap<>();
        boolean caido;

        Falso() {
            super("http://127.0.0.1:1", Duration.ofSeconds(1));
        }

        @Override
        public Map<String, Double> instante(String consulta) {
            if (caido) {
                return super.instante(consulta); // conexión rechazada de verdad
            }
            return consulta.startsWith("histogram") ? latencia : consulta.startsWith("(") ? errores : trafico;
        }

        void pone(String servicio, double p95, double proporcion, double porSegundo) {
            latencia.put(servicio, p95);
            errores.put(servicio, proporcion);
            trafico.put(servicio, porSegundo);
        }
    }

    private final Falso prometheus = new Falso();
    private final PrometheusMeterRegistry medidas = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final Vigilancia vigilancia = new Vigilancia(prometheus,
            new Propiedades("", Duration.ofSeconds(1), List.of("pagos", "monolito"), "1m", 0.5, "", "", ""),
            new ModeloEnUso(new Modelo("prueba", "", new Parametros(50, 128, 2, 23, 200, 360), 2.0,
                    Map.of("pagos", new LineaBase(1.8, Series.normales(300, 1)))), "7"),
            medidas, Clock.fixed(Instant.ofEpochSecond(1000), ZoneOffset.UTC));

    private void revisar(int veces) {
        for (int i = 0; i < veces; i++) {
            vigilancia.revisar();
        }
    }

    private double valor(String serie) {
        return medidas.scrape().lines().filter(l -> l.startsWith(serie + " ")).findFirst()
                .map(l -> Double.parseDouble(l.substring(serie.length() + 1)))
                .orElseThrow(() -> new AssertionError("no existe " + serie + " en\n" + medidas.scrape()));
    }

    @Test
    void publicaElPuntajeElUmbralYLaContribucion() {
        prometheus.pone("pagos", 0.020, 0, 20);
        revisar(2);
        double normal = valor("ticketera_anomalia_puntaje{objetivo=\"pagos\"}");
        assertThat(normal).isPositive().isLessThan(1.8);
        assertThat(valor("ticketera_anomalia_umbral{objetivo=\"pagos\"}")).isEqualTo(1.8);
        assertThat(valor("ticketera_anomalia_ultima_consulta_segundos")).isEqualTo(1000);
        assertThat(valor("ticketera_anomalia_modelo{arboles=\"50\",muestra=\"128\",origen=\"prueba\",ventana=\"2\",version=\"7\"}"))
                .isEqualTo(1);

        prometheus.pone("pagos", 0.020, 0.3, 20);
        revisar(2);
        assertThat(valor("ticketera_anomalia_puntaje{objetivo=\"pagos\"}")).isGreaterThan(1.8);
        assertThat(valor("ticketera_anomalia_contribucion{objetivo=\"pagos\",senal=\"errores\"}"))
                .isGreaterThan(valor("ticketera_anomalia_contribucion{objetivo=\"pagos\",senal=\"trafico\"}"));
    }

    @Test
    void unServicioSinLineaBaseCalientaYDespuesPuntua() {
        prometheus.pone("monolito", 0.050, 0, 10);
        revisar(200);
        assertThat(valor("ticketera_anomalia_puntaje{objetivo=\"monolito\"}")).isNaN();
        assertThat(valor("ticketera_anomalia_lecturas_total{objetivo=\"monolito\",resultado=\"calentando\"}")).isEqualTo(200);
        revisar(2);
        assertThat(valor("ticketera_anomalia_puntaje{objetivo=\"monolito\"}")).isPositive();
    }

    @Test
    void sinSeriesOConPocoTraficoNoInventaUnPuntaje() {
        prometheus.pone("pagos", 0.020, 0, 0.1);
        revisar(3);
        assertThat(valor("ticketera_anomalia_puntaje{objetivo=\"pagos\"}")).isNaN();
        assertThat(valor("ticketera_anomalia_lecturas_total{objetivo=\"pagos\",resultado=\"sin_trafico\"}")).isEqualTo(3);
        assertThat(valor("ticketera_anomalia_lecturas_total{objetivo=\"monolito\",resultado=\"sin_datos\"}")).isEqualTo(3);
    }

    @Test
    void conPrometheusCaidoSigueVivoYSeRecupera() {
        prometheus.pone("pagos", 0.020, 0, 20);
        revisar(2);
        prometheus.caido = true;
        revisar(1);
        assertThat(valor("ticketera_anomalia_puntaje{objetivo=\"pagos\"}")).isNaN();
        assertThat(vigilancia.health().getStatus()).isEqualTo(Status.DOWN);
        prometheus.caido = false;
        revisar(2);
        assertThat(valor("ticketera_anomalia_puntaje{objetivo=\"pagos\"}")).isPositive();
        assertThat(vigilancia.health().getStatus()).isEqualTo(Status.UP);
    }
}
