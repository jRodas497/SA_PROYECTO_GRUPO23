package ticketera.anomalias.prometheus;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Cliente de la API HTTP de Prometheus. Todas las consultas agrupan por la etiqueta {@code servicio}. */
public class Prometheus {

    /** Prometheus no contestó, contestó un error o algo que no se entiende. */
    public static class NoDisponible extends RuntimeException {
        NoDisponible(String mensaje, Throwable causa) {
            super(mensaje, causa);
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final URI base;
    private final Duration plazo;

    public Prometheus(String url, Duration plazo) {
        this.base = URI.create(url.endsWith("/") ? url : url + "/");
        this.plazo = plazo;
    }

    /** Valor actual por servicio. Los que no son un número (0/0 sin tráfico) no aparecen. */
    public Map<String, Double> instante(String consulta) {
        Map<String, Double> valores = new HashMap<>();
        for (JsonNode serie : pedir("api/v1/query", Map.of("query", consulta))) {
            double valor = numero(serie.path("value").path(1));
            if (Double.isFinite(valor)) {
                valores.put(serie.path("metric").path("servicio").asString(), valor);
            }
        }
        return valores;
    }

    /** Valores por servicio y por segundo Unix, para capturar los datos de la calibración. */
    public Map<String, Map<Long, Double>> rango(String consulta, long inicio, long fin, int paso) {
        Map<String, Map<Long, Double>> valores = new HashMap<>();
        for (JsonNode serie : pedir("api/v1/query_range", Map.of("query", consulta, "start", "" + inicio, "end", "" + fin,
                "step", "" + paso))) {
            Map<Long, Double> puntos = valores.computeIfAbsent(serie.path("metric").path("servicio").asString(),
                    s -> new TreeMap<>());
            for (JsonNode punto : serie.path("values")) {
                double valor = numero(punto.path(1));
                if (Double.isFinite(valor)) {
                    puntos.put((long) punto.path(0).asDouble(), valor);
                }
            }
        }
        return valores;
    }

    private JsonNode pedir(String ruta, Map<String, String> parametros) {
        String cuerpo = parametros.entrySet().stream()
                .map(p -> p.getKey() + "=" + URLEncoder.encode(p.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest peticion = HttpRequest.newBuilder(base.resolve(ruta)).timeout(plazo)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(cuerpo)).build();
        try {
            HttpResponse<byte[]> respuesta = http.send(peticion, HttpResponse.BodyHandlers.ofByteArray());
            JsonNode json = JSON.readTree(respuesta.body());
            if (respuesta.statusCode() != 200 || !"success".equals(json.path("status").asString(""))) {
                throw new NoDisponible("Prometheus respondió %d: %s".formatted(respuesta.statusCode(),
                        json.path("error").asString("sin detalle")), null);
            }
            return json.path("data").path("result");
        } catch (IOException | JacksonException e) {
            throw new NoDisponible("No se pudo consultar Prometheus: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoDisponible("Consulta interrumpida", e);
        }
    }

    /** Prometheus manda los números como texto, y también NaN, +Inf y -Inf. */
    private static double numero(JsonNode texto) {
        return switch (texto.asString("NaN")) {
            case "NaN" -> Double.NaN;
            case "+Inf" -> Double.POSITIVE_INFINITY;
            case "-Inf" -> Double.NEGATIVE_INFINITY;
            case String s -> Double.parseDouble(s);
        };
    }
}
