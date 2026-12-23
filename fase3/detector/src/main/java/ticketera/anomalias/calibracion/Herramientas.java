package ticketera.anomalias.calibracion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import ticketera.anomalias.calibracion.Calibrador.Resultado;
import ticketera.anomalias.calibracion.Datos.Fila;
import ticketera.anomalias.mlflow.Mlflow;
import ticketera.anomalias.nucleo.ModeloJson;
import ticketera.anomalias.prometheus.Consultas;
import ticketera.anomalias.prometheus.Prometheus;
import tools.jackson.databind.json.JsonMapper;

/**
 * Órdenes de línea de comandos.
 *
 * <pre>
 * capturar --plan=plan.json --prometheus=http://... --salida=datos.json
 * calibrar --datos=datos.json --salida=carpeta [--semilla=23] [--mlflow=http://... [--alias=produccion]]
 * </pre>
 */
public final class Herramientas {

    public static final Set<String> ORDENES = Set.of("capturar", "calibrar");
    static final String MODELO = "ticketera-detector-rcf";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Herramientas() {
    }

    public static void ejecutar(String orden, String[] argumentos) throws IOException {
        Map<String, String> opciones = new HashMap<>();
        for (String a : argumentos) {
            String[] partes = a.split("=", 2);
            if (!a.startsWith("--") || partes.length != 2) {
                throw new IllegalArgumentException("Se esperaba --opcion=valor: " + a);
            }
            opciones.put(partes[0].substring(2), partes[1]);
        }
        if (orden.equals("capturar")) {
            capturar(opciones);
        } else {
            calibrar(opciones);
        }
    }

    private static void capturar(Map<String, String> opciones) throws IOException {
        Datos plan = JSON.readValue(Files.readAllBytes(Path.of(exigir(opciones, "plan"))), Datos.class);
        Datos datos = capturar(plan, new Prometheus(exigir(opciones, "prometheus"), Duration.ofSeconds(30)));
        Files.write(Path.of(exigir(opciones, "salida")), JSON.writeValueAsBytes(datos));
        datos.lecturas().forEach((servicio, filas) -> System.out.printf("%s: %d lecturas, %d completas%n", servicio,
                filas.size(), filas.stream().filter(f -> f.senales(Calibrador.TRAFICO_MINIMO) != null).count()));
    }

    /** Lee cada servicio que aparece en los episodios, desde el entrenamiento hasta la cola del último. */
    static Datos capturar(Datos plan, Prometheus prometheus) {
        Set<String> servicios = new java.util.TreeSet<>(plan.episodios().stream().map(Datos.Episodio::objetivo).toList());
        Consultas consultas = new Consultas(String.join("|", servicios), "1m");
        long inicio = plan.entrenamiento().inicio();
        long fin = plan.episodios().stream().mapToLong(Datos.Episodio::fin).max().orElse(plan.validacion().fin())
                + Calibrador.COLA;
        var latencia = rango(prometheus, consultas.latencia(), inicio, fin, plan.paso());
        var errores = rango(prometheus, consultas.errores(), inicio, fin, plan.paso());
        var trafico = rango(prometheus, consultas.trafico(), inicio, fin, plan.paso());
        var lentas = rango(prometheus, consultas.lentas(plan.sloSegundos()), inicio, fin, plan.paso());
        Map<String, List<Fila>> lecturas = new TreeMap<>();
        for (String s : servicios) {
            List<Fila> filas = new ArrayList<>();
            for (long t = inicio; t <= fin; t += plan.paso()) {
                filas.add(new Fila(t, valor(latencia, s, t), valor(errores, s, t), valor(trafico, s, t), valor(lentas, s, t)));
            }
            lecturas.put(s, filas);
        }
        return new Datos(plan.origen(), plan.descripcion(), plan.paso(), plan.sloSegundos(), plan.sloObjetivo(),
                plan.entrenamiento(), plan.validacion(), plan.episodios(), lecturas);
    }

    /** Prometheus no devuelve más de 11 000 puntos por consulta: se pide por tramos. */
    private static Map<String, Map<Long, Double>> rango(Prometheus p, String consulta, long inicio, long fin, int paso) {
        Map<String, Map<Long, Double>> todo = new HashMap<>();
        for (long desde = inicio; desde <= fin; desde += 10_000L * paso) {
            p.rango(consulta, desde, Math.min(fin, desde + 9_999L * paso), paso)
                    .forEach((s, puntos) -> todo.computeIfAbsent(s, x -> new HashMap<>()).putAll(puntos));
        }
        return todo;
    }

    /** Seis cifras bastan, y dejan el archivo de datos legible. */
    private static Double valor(Map<String, Map<Long, Double>> valores, String servicio, long t) {
        Double v = valores.getOrDefault(servicio, Map.of()).get(t);
        return v == null ? null : Math.round(v * 1e6) / 1e6;
    }

    private static void calibrar(Map<String, String> opciones) throws IOException {
        byte[] contenido = Files.readAllBytes(Path.of(exigir(opciones, "datos")));
        Datos datos = JSON.readValue(contenido, Datos.class);
        long semilla = Long.parseLong(opciones.getOrDefault("semilla", "23"));
        // La fecha es la de los datos, no la de hoy: calibrar otra vez da el mismo archivo
        String creado = Instant.ofEpochSecond(datos.validacion().fin()).toString();
        List<Resultado> resultados = new Calibrador(datos, semilla, creado).calibrar(Calibrador.rejilla());
        byte[] modelo = ModeloJson.escribir(resultados.getFirst().modelo());
        String informe = Informe.de(datos, resultados);
        Path salida = Files.createDirectories(Path.of(exigir(opciones, "salida")));
        Files.write(salida.resolve("modelo.json"), modelo);
        Files.writeString(salida.resolve("informe.md"), informe);
        System.out.println(informe.substring(0, informe.indexOf("## Combinaciones")));
        if (opciones.containsKey("mlflow")) {
            registrar(new Mlflow(opciones.get("mlflow")), datos, resultados, modelo, informe, contenido, opciones.get("alias"));
        }
    }

    private static void registrar(Mlflow mlflow, Datos datos, List<Resultado> resultados, byte[] modelo, String informe,
            byte[] contenido, String alias) {
        String experimento = mlflow.experimento(MODELO);
        for (Resultado r : resultados) {
            mlflow.ejecucion(experimento, "candidato-" + r.candidato().nombre(), parametros(r), metricas(r),
                    Map.of("tipo", "candidato", "datos", datos.origen()));
        }
        Resultado mejor = resultados.getFirst();
        String ejecucion = mlflow.ejecucion(experimento, "elegido-" + mejor.candidato().nombre(), parametros(mejor),
                metricas(mejor), Map.of("tipo", "elegido", "datos", datos.origen(), "mlflow.note.content", datos.descripcion()));
        mlflow.artefacto(ejecucion, "modelo/modelo.json", modelo);
        mlflow.artefacto(ejecucion, "informe.md", informe.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mlflow.artefacto(ejecucion, "datos.json", contenido);
        String version = mlflow.version(MODELO, ejecucion, "modelo", "Calibrado con datos de origen " + datos.origen());
        if (alias != null) {
            mlflow.alias(MODELO, alias, version);
        }
        System.out.printf("MLflow: experimento %s, ejecución %s, %s versión %s%s%n", experimento, ejecucion, MODELO, version,
                alias == null ? " (sin alias: el detector no la usa todavía)" : " con alias " + alias);
    }

    private static Map<String, String> parametros(Resultado r) {
        var p = r.modelo().parametros();
        Map<String, String> parametros = new LinkedHashMap<>(Map.of("arboles", "" + p.arboles(), "muestra", "" + p.muestra(),
                "ventana", "" + p.ventana(), "semilla", "" + p.semilla(), "margen", "" + r.candidato().margen()));
        r.modelo().lineasBase().forEach((servicio, base) -> parametros.put("umbral." + servicio, "" + base.umbral()));
        return parametros;
    }

    private static Map<String, Double> metricas(Resultado r) {
        Map<String, Double> metricas = new LinkedHashMap<>();
        metricas.put("falsas_alarmas", (double) r.falsasAlarmas());
        metricas.put("prueba.falsas_alarmas", (double) r.falsasEnPrueba());
        metricas.put("normal_sobre_umbral", r.normalSobreUmbral());
        metricas.put("horas_normales", r.horasNormales());
        for (String conjunto : List.of("calibracion", "prueba")) {
            metricas.put(conjunto + ".fallas", (double) r.fallas(conjunto));
            metricas.put(conjunto + ".omitidas", (double) r.omitidos(conjunto));
            metricas.put(conjunto + ".demora_media_s", r.demoraMedia(conjunto));
        }
        return metricas;
    }

    private static String exigir(Map<String, String> opciones, String nombre) {
        String valor = opciones.get(nombre);
        if (valor == null) {
            throw new IllegalArgumentException("Falta --" + nombre);
        }
        return valor;
    }
}
