package ticketera.anomalias.mlflow;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cliente de la API REST de MLflow 3: experimentos, ejecuciones, artefactos y registro de modelos. No existe un cliente
 * oficial de Java para los artefactos por proxy sin traer sus dependencias, y aquí solo hacen falta diez llamadas.
 */
public class Mlflow {

    /** MLflow no contestó o rechazó la petición. */
    public static class Falla extends RuntimeException {
        private final String codigo;

        Falla(String mensaje, String codigo, Throwable causa) {
            super(mensaje, causa);
            this.codigo = codigo;
        }

        boolean es(String otro) {
            return otro.equals(codigo);
        }
    }

    /** Una versión del modelo y el contenido de su artefacto. */
    public record VersionDescargada(String version, byte[] contenido) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String API = "api/2.0/mlflow/";

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final URI base;

    public Mlflow(String url) {
        this.base = URI.create(url.endsWith("/") ? url : url + "/");
    }

    public String experimento(String nombre) {
        try {
            return pedir("GET", API + "experiments/get-by-name?experiment_name=" + codificar(nombre), null)
                    .path("experiment").path("experiment_id").asString();
        } catch (Falla e) {
            if (!e.es("RESOURCE_DOES_NOT_EXIST")) {
                throw e;
            }
            return pedir("POST", API + "experiments/create", Map.of("name", nombre)).path("experiment_id").asString();
        }
    }

    /** Crea una ejecución terminada con sus parámetros, métricas y etiquetas, y devuelve su id. */
    public String ejecucion(String experimento, String nombre, Map<String, String> parametros, Map<String, Double> metricas,
            Map<String, String> etiquetas) {
        long ahora = System.currentTimeMillis();
        String id = pedir("POST", API + "runs/create", Map.of("experiment_id", experimento, "run_name", nombre,
                "start_time", ahora)).path("run").path("info").path("run_id").asString();
        pedir("POST", API + "runs/log-batch", Map.of("run_id", id,
                "params", parametros.entrySet().stream().map(p -> Map.of("key", p.getKey(), "value", p.getValue())).toList(),
                "metrics", metricas.entrySet().stream().filter(m -> Double.isFinite(m.getValue()))
                        .map(m -> Map.of("key", m.getKey(), "value", m.getValue(), "timestamp", ahora, "step", 0)).toList(),
                "tags", etiquetas.entrySet().stream().map(t -> Map.of("key", t.getKey(), "value", t.getValue())).toList()));
        pedir("POST", API + "runs/update", Map.of("run_id", id, "status", "FINISHED", "end_time", System.currentTimeMillis()));
        return id;
    }

    public void artefacto(String ejecucion, String nombre, byte[] contenido) {
        enviar(HttpRequest.newBuilder(base.resolve(rutaDe(ejecucion) + "/" + nombre))
                .header("Content-Type", "application/octet-stream").PUT(BodyPublishers.ofByteArray(contenido)));
    }

    /** Registra la carpeta {@code ruta} de la ejecución como una versión nueva del modelo y devuelve su número. */
    public String version(String modelo, String ejecucion, String ruta, String descripcion) {
        try {
            pedir("POST", API + "registered-models/create", Map.of("name", modelo));
        } catch (Falla e) {
            if (!e.es("RESOURCE_ALREADY_EXISTS")) {
                throw e;
            }
        }
        return pedir("POST", API + "model-versions/create", Map.of("name", modelo, "run_id", ejecucion,
                "source", "runs:/" + ejecucion + "/" + ruta, "description", descripcion))
                .path("model_version").path("version").asString();
    }

    public void alias(String modelo, String alias, String version) {
        pedir("POST", API + "registered-models/alias", Map.of("name", modelo, "alias", alias, "version", version));
    }

    /** Descarga {@code archivo} de la versión que tiene el alias. */
    public VersionDescargada descargar(String modelo, String alias, String archivo) {
        JsonNode version = pedir("GET", API + "registered-models/alias?name=" + codificar(modelo) + "&alias=" + codificar(alias),
                null).path("model_version");
        byte[] contenido = enviar(HttpRequest.newBuilder(base.resolve(rutaDe(version.path("run_id").asString()) + "/" + archivo))
                .GET());
        return new VersionDescargada(version.path("version").asString(), contenido);
    }

    /** Ruta del proxy de artefactos: MLflow los guarda en su disco y los clientes no necesitan acceso a él. */
    private String rutaDe(String ejecucion) {
        String uri = pedir("GET", API + "runs/get?run_id=" + codificar(ejecucion), null)
                .path("run").path("info").path("artifact_uri").asString();
        if (!uri.startsWith("mlflow-artifacts:/")) {
            throw new Falla("MLflow no sirve los artefactos por HTTP: " + uri, null, null);
        }
        // mlflow-artifacts:/1/<id>/artifacts, o con el servidor: mlflow-artifacts://host:5000/1/<id>/artifacts
        return "api/2.0/mlflow-artifacts/artifacts" + URI.create(uri).getPath();
    }

    private JsonNode pedir(String metodo, String ruta, Map<String, ?> cuerpo) {
        HttpRequest.Builder peticion = HttpRequest.newBuilder(base.resolve(ruta)).header("Content-Type", "application/json");
        return JSON.readTree(enviar(cuerpo == null ? peticion.GET()
                : peticion.method(metodo, BodyPublishers.ofByteArray(JSON.writeValueAsBytes(cuerpo)))));
    }

    private byte[] enviar(HttpRequest.Builder peticion) {
        HttpRequest lista = peticion.timeout(Duration.ofSeconds(20)).build();
        String que = lista.method() + " " + lista.uri().getPath();
        try {
            HttpResponse<byte[]> respuesta = http.send(lista, HttpResponse.BodyHandlers.ofByteArray());
            if (respuesta.statusCode() / 100 != 2) {
                throw new Falla("MLflow respondió %d a %s: %s".formatted(respuesta.statusCode(), que,
                        campo(respuesta.body(), "message")), campo(respuesta.body(), "error_code"), null);
            }
            return respuesta.body();
        } catch (IOException e) {
            throw new Falla("No se pudo hablar con MLflow (" + que + "): " + e, null, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Falla("Petición interrumpida", null, e);
        }
    }

    private static String campo(byte[] cuerpo, String nombre) {
        try {
            return JSON.readTree(cuerpo).path(nombre).asString("");
        } catch (JacksonException e) {
            return "";
        }
    }

    private static String codificar(String texto) {
        return URLEncoder.encode(texto, StandardCharsets.UTF_8);
    }
}
