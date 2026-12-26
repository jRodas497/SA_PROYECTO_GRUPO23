package ticketera.anomalias.servicio;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;

/** El servicio completo sin Prometheus ni MLflow: tiene que arrancar igual, con el modelo de la imagen. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {"detector.prometheus=http://127.0.0.1:1",
        "detector.mlflow=http://127.0.0.1:1", "detector.intervalo=200ms"})
class ArranqueTest {

    @LocalServerPort
    private int puerto;
    @Autowired
    private ModeloEnUso enUso;

    private HttpResponse<String> pedir(String ruta) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + ruta)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void respondeSaludYMetricasAunqueNoHayaDependencias() throws Exception {
        assertThat(enUso.version()).isEqualTo("empaquetado");
        assertThat(enUso.modelo().lineasBase()).containsKey("pagos");
        Thread.sleep(500);
        assertThat(pedir("/health/liveness").statusCode()).isEqualTo(200);
        assertThat(pedir("/health/readiness").statusCode()).isEqualTo(200);
        assertThat(pedir("/health").statusCode()).isEqualTo(503);
        assertThat(pedir("/metrics").body()).contains("ticketera_anomalia_modelo{", "version=\"empaquetado\"")
                .containsPattern("ticketera_anomalia_lecturas_total\\{objetivo=\"pagos\",resultado=\"error\"\\} [1-9]");
        assertThat(pedir("/env").statusCode()).isEqualTo(404);
    }
}
