package ticketera.anomalias.mlflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import ticketera.anomalias.ServidorFalso;
import ticketera.anomalias.ServidorFalso.Respuesta;

/** Con la forma de las respuestas de un MLflow 3.18.2 real, salvo la 403, que no se comprobó contra uno. */
class MlflowTest {

    @Test
    void descargaElArtefactoDeLaVersionConAlias() throws IOException {
        try (var falso = new ServidorFalso((linea, cuerpo) -> {
            if (linea.startsWith("GET /api/2.0/mlflow/registered-models/alias?name=m&alias=produccion ")
                    || linea.equals("GET /api/2.0/mlflow/registered-models/alias?name=m&alias=produccion")) {
                return new Respuesta(200, "{\"model_version\":{\"name\":\"m\",\"version\":\"3\",\"run_id\":\"abc\"}}");
            }
            if (linea.equals("GET /api/2.0/mlflow/runs/get?run_id=abc")) {
                return new Respuesta(200, "{\"run\":{\"info\":{\"artifact_uri\":\"mlflow-artifacts:/1/abc/artifacts\"}}}");
            }
            return linea.equals("GET /api/2.0/mlflow-artifacts/artifacts/1/abc/artifacts/modelo/modelo.json")
                    ? new Respuesta(200, "contenido") : new Respuesta(404, "{}");
        })) {
            Mlflow.VersionDescargada v = new Mlflow(falso.url()).descargar("m", "produccion", "modelo/modelo.json");
            assertThat(v.version()).isEqualTo("3");
            assertThat(new String(v.contenido())).isEqualTo("contenido");
        }
    }

    @Test
    void creaElExperimentoSoloSiNoExiste() throws IOException {
        try (var falso = new ServidorFalso((linea, cuerpo) -> linea.startsWith("GET")
                ? new Respuesta(404, "{\"error_code\":\"RESOURCE_DOES_NOT_EXIST\",\"message\":\"no\"}")
                : new Respuesta(200, "{\"experiment_id\":\"5\"}"))) {
            assertThat(new Mlflow(falso.url()).experimento("mi experimento")).isEqualTo("5");
            assertThat(falso.recibidas).containsExactly(
                    "GET /api/2.0/mlflow/experiments/get-by-name?experiment_name=mi+experimento\n",
                    "POST /api/2.0/mlflow/experiments/create\n{\"name\":\"mi experimento\"}");
        }
    }

    @Test
    void unaFallaDiceQueRespondioMlflow() throws IOException {
        try (var falso = new ServidorFalso((linea, cuerpo) -> new Respuesta(403,
                "{\"error_code\":\"PERMISSION_DENIED\",\"message\":\"Invalid Host header\"}"))) {
            assertThatThrownBy(() -> new Mlflow(falso.url()).experimento("x")).isInstanceOf(Mlflow.Falla.class)
                    .hasMessageContaining("403").hasMessageContaining("Invalid Host header");
        }
        assertThatThrownBy(() -> new Mlflow("http://127.0.0.1:1").experimento("x")).isInstanceOf(Mlflow.Falla.class);
    }
}
