package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.PropiedadesDeSeguridad;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.ListarEventosRequest;

/** MetricasDeLlamadasTest llama al servicio de Catálogo, que existe con cualquier destino, y comprueba las series que publica /actuator/prometheus */
@Testcontainers(disabledWithoutDocker = true)
class MetricasDeLlamadasTest {

    /** POSTGRES es la base real, donde también se bloquea una tabla para que una llamada tarde */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    /** HTTP es el cliente que lee las métricas */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** BASE es el nombre de la base lógica de la prueba */
    private static final String BASE = "llamadas";

    /** SERVICIO es el nombre del servicio al que llama la prueba */
    private static final String SERVICIO = "ticketera.v1.CatalogoService";

    /** METODO es el método al que llama la prueba */
    private static final String METODO = "ListarEventos";

    /** SERIE separa el nombre, las etiquetas y el valor de una línea de Prometheus */
    private static final Pattern SERIE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)\\{(.*)\\} (\\S+)$");

    /** ETIQUETA separa el nombre y el valor de cada etiqueta */
    private static final Pattern ETIQUETA = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"([^\"]*)\"");

    /** emisor publica el JWKS con el que se validan los tokens */
    private static EmisorDePrueba emisor;

    /** contexto es el monolito completo con el destino por defecto */
    private static ConfigurableApplicationContext contexto;

    /** canal es el cliente del puerto gRPC */
    private static ManagedChannel canal;

    /** arrancar prepara la base, levanta el monolito y abre el canal */
    @BeforeAll
    static void arrancar() throws SQLException {
        crearBase();
        emisor = new EmisorDePrueba(LLAVE);
        contexto = monolito();
        canal = canal(contexto);
    }

    /** detener cierra el canal, la aplicación y el emisor */
    @AfterAll
    static void detener() {
        canal.shutdownNow();
        contexto.close();
        emisor.close();
    }

    /**
     * lasMetricasCorrenPorFueraDeLosDemasInterceptores verifica el orden real de los interceptores globales; solo la
     * traza va por fuera de las métricas, para cubrir también los rechazos
     */
    @Test
    void lasMetricasCorrenPorFueraDeLosDemasInterceptores() {
        List<Object> interceptores =
                new ArrayList<>(contexto.getBeansWithAnnotation(GlobalServerInterceptor.class).values());
        AnnotationAwareOrderComparator.sort(interceptores);

        assertEquals(List.of("InterceptorDeTrazas=-1", "InterceptorDeMetricas=0", "GrpcExceptionHandlerInterceptor=1",
                        "InterceptorDeCorrelacion=6", "InterceptorDeLimite=8", "InterceptorDeSeguridad=11"),
                interceptores.stream()
                        .map(cada -> cada.getClass().getSimpleName() + "=" + OrderUtils.getOrder(cada.getClass()))
                        .toList());
    }

    /** cuentaLasLlamadasAceptadasYLasRechazadasSinToken verifica OK y Unauthenticated */
    @Test
    void cuentaLasLlamadasAceptadasYLasRechazadasSinToken() throws Exception {
        Map<String, Double> antes = contadas(contexto);
        double duraciones = duraciones(contexto);

        comprador(canal).withDeadlineAfter(10, TimeUnit.SECONDS).listarEventos(ListarEventosRequest.getDefaultInstance());
        StatusRuntimeException sinToken = assertThrows(StatusRuntimeException.class,
                () -> CatalogoServiceGrpc.newBlockingStub(canal)
                        .listarEventos(ListarEventosRequest.getDefaultInstance()));

        assertEquals(Status.Code.UNAUTHENTICATED, sinToken.getStatus().getCode());
        assertEquals(Map.of("OK", 1.0, "Unauthenticated", 1.0), diferencia(antes, contadas(contexto)));
        assertEquals(2.0, duraciones(contexto) - duraciones);
    }

    /** elPlazoVencidoSumaUnaSolaVez verifica DeadlineExceeded con la tabla de eventos bloqueada */
    @Test
    void elPlazoVencidoSumaUnaSolaVez() throws Exception {
        Map<String, Double> antes = contadas(contexto);
        double duraciones = duraciones(contexto);

        try (Connection bloqueo = bloquearEventos()) {
            StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                    () -> comprador(canal).withDeadlineAfter(1, TimeUnit.SECONDS)
                            .listarEventos(ListarEventosRequest.getDefaultInstance()));
            assertEquals(Status.Code.DEADLINE_EXCEEDED, falla.getStatus().getCode());
        }

        exigirUnaSola(antes, duraciones, "DeadlineExceeded");
    }

    /** laCancelacionDelClienteSumaUnaSolaVez verifica Canceled cuando el cliente desiste con la llamada en curso */
    @Test
    void laCancelacionDelClienteSumaUnaSolaVez() throws Exception {
        Map<String, Double> antes = contadas(contexto);
        double duraciones = duraciones(contexto);

        try (Connection bloqueo = bloquearEventos();
                Context.CancellableContext cancelable = Context.current().withCancellation()) {
            Runnable consulta = () -> comprador(canal).listarEventos(ListarEventosRequest.getDefaultInstance());
            CompletableFuture<Void> llamada = CompletableFuture.runAsync(cancelable.wrap(consulta));
            esperar(() -> esperandoBloqueo() > 0);
            cancelable.cancel(null);
            CompletionException falla = assertThrows(CompletionException.class, llamada::join);
            assertTrue(falla.getMessage().contains("CANCELLED"), falla.getMessage());
        }

        exigirUnaSola(antes, duraciones, "Canceled");
    }

    /** elHistogramaTieneLosBucketsAcordados verifica los límites en segundos y las etiquetas de cada serie */
    @Test
    void elHistogramaTieneLosBucketsAcordados() throws Exception {
        comprador(canal).listarEventos(ListarEventosRequest.getDefaultInstance());
        String texto = metricas(contexto);

        assertEquals(List.of(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, Double.POSITIVE_INFINITY),
                series(texto, "grpc_server_handling_seconds_bucket").stream()
                        .filter(MetricasDeLlamadasTest::esDelMetodo)
                        .map(serie -> serie.etiquetas().get("le"))
                        .map(limite -> "+Inf".equals(limite) ? Double.POSITIVE_INFINITY : Double.parseDouble(limite))
                        .toList());
        for (Serie serie : series(texto, "grpc_server_handling_seconds_bucket")) {
            assertEquals(Set.of("grpc_method", "grpc_service", "le"), serie.etiquetas().keySet());
        }
        assertFalse(series(texto, "grpc_server_handled_total").isEmpty());
        for (Serie serie : series(texto, "grpc_server_handled_total")) {
            assertEquals(Set.of("grpc_code", "grpc_method", "grpc_service"), serie.etiquetas().keySet());
        }
        assertFalse(Pattern.compile("[{,]servicio=\"").matcher(texto).find());
    }

    /** conElDestinoGrpcTambienSeCuenta verifica que la medición no depende de dónde esté Inventario */
    @Test
    void conElDestinoGrpcTambienSeCuenta() throws Exception {
        try (ConfigurableApplicationContext remoto = monolito("--ticketera.inventario.destino=grpc")) {
            ManagedChannel otro = canal(remoto);
            try {
                comprador(otro).listarEventos(ListarEventosRequest.getDefaultInstance());
            } finally {
                otro.shutdownNow();
            }

            assertEquals(Map.of("OK", 1.0), contadas(remoto));
        }
    }

    /** exigirUnaSola espera a que el servicio termine la llamada y comprueba que sumó una sola vez con el código dado */
    private static void exigirUnaSola(Map<String, Double> antes, double duraciones, String codigo) throws Exception {
        esperar(() -> esperandoBloqueo() == 0 && leer().containsKey(codigo));
        Thread.sleep(500);

        assertEquals(Map.of(codigo, 1.0), diferencia(antes, contadas(contexto)));
        assertEquals(1.0, duraciones(contexto) - duraciones);
    }

    /** bloquearEventos abre una conexión que retiene la tabla de eventos hasta que se cierra */
    private static Connection bloquearEventos() throws SQLException {
        Connection conexion = conexion(BASE);
        try (Statement sentencia = conexion.createStatement()) {
            conexion.setAutoCommit(false);
            sentencia.execute("LOCK TABLE catalogo.evento IN ACCESS EXCLUSIVE MODE");
        } catch (SQLException falla) {
            conexion.close();
            throw falla;
        }
        return conexion;
    }

    /** contadas devuelve cuántas llamadas del método se han contado con cada código */
    private static Map<String, Double> contadas(ConfigurableApplicationContext monolito)
            throws IOException, InterruptedException {
        Map<String, Double> porCodigo = new TreeMap<>();
        for (Serie serie : series(metricas(monolito), "grpc_server_handled_total")) {
            if (esDelMetodo(serie)) {
                porCodigo.put(serie.etiquetas().get("grpc_code"), serie.valor());
            }
        }
        return porCodigo;
    }

    /** leer es contadas sin excepciones comprobadas, para usarla en una condición */
    private static Map<String, Double> leer() {
        try {
            return contadas(contexto);
        } catch (IOException | InterruptedException falla) {
            throw new IllegalStateException(falla);
        }
    }

    /** duraciones devuelve cuántas duraciones del método se han medido */
    private static double duraciones(ConfigurableApplicationContext monolito)
            throws IOException, InterruptedException {
        return series(metricas(monolito), "grpc_server_handling_seconds_count").stream()
                .filter(MetricasDeLlamadasTest::esDelMetodo)
                .mapToDouble(Serie::valor)
                .sum();
    }

    /** esDelMetodo indica si la serie es del método que llama la prueba */
    private static boolean esDelMetodo(Serie serie) {
        return SERVICIO.equals(serie.etiquetas().get("grpc_service"))
                && METODO.equals(serie.etiquetas().get("grpc_method"));
    }

    /** diferencia devuelve lo que creció cada código entre dos lecturas */
    private static Map<String, Double> diferencia(Map<String, Double> antes, Map<String, Double> despues) {
        Map<String, Double> crecio = new LinkedHashMap<>();
        despues.forEach((codigo, valor) -> {
            double delta = valor - antes.getOrDefault(codigo, 0.0);
            if (delta != 0) {
                crecio.put(codigo, delta);
            }
        });
        return crecio;
    }

    /** series devuelve las líneas de una métrica con sus etiquetas y su valor */
    private static List<Serie> series(String texto, String nombre) {
        return texto.lines()
                .map(SERIE::matcher)
                .filter(Matcher::matches)
                .filter(linea -> linea.group(1).equals(nombre))
                .map(linea -> {
                    Map<String, String> etiquetas = new LinkedHashMap<>();
                    Matcher etiqueta = ETIQUETA.matcher(linea.group(2));
                    while (etiqueta.find()) {
                        etiquetas.put(etiqueta.group(1), etiqueta.group(2));
                    }
                    return new Serie(etiquetas, Double.parseDouble(linea.group(3)));
                })
                .toList();
    }

    /** metricas lee la ruta de Prometheus por el puerto HTTP */
    private static String metricas(ConfigurableApplicationContext monolito) throws IOException, InterruptedException {
        int puerto = monolito.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        HttpResponse<String> respuesta = HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, respuesta.statusCode());
        return respuesta.body();
    }

    /** comprador devuelve el cliente de Catálogo con un token válido de comprador */
    private static CatalogoServiceGrpc.CatalogoServiceBlockingStub comprador(ManagedChannel destino) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos("comprador")));
        return CatalogoServiceGrpc.newBlockingStub(destino)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    /** monolito arranca la aplicación real con puertos libres y con Kafka, el registro y Redis cerrados */
    private static ConfigurableApplicationContext monolito(String... extra) {
        PropiedadesDeSeguridad seguridad = emisor.propiedades();
        List<String> argumentos = new ArrayList<>(List.of(
                "--POSTGRES_HOST=" + POSTGRES.getHost(),
                "--POSTGRES_PUERTO=" + POSTGRES.getMappedPort(5432),
                "--POSTGRES_BASE=" + BASE,
                "--POSTGRES_USUARIO=" + POSTGRES.getUsername(),
                "--POSTGRES_CONTRASENA=" + POSTGRES.getPassword(),
                "--spring.grpc.server.port=0",
                "--spring.data.redis.port=1",
                "--ticketera.eventos.intervalo=10m",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1",
                "--ticketera.seguridad.emisor=" + seguridad.emisor(),
                "--ticketera.seguridad.jwks-uri=" + seguridad.jwksUri(),
                "--ticketera.seguridad.audiencia=" + seguridad.audiencia(),
                "--ticketera.seguridad.jwks-tiempo-limite=2s"));
        argumentos.addAll(List.of(extra));
        return new SpringApplicationBuilder(Aplicacion.class)
                .initializers(SinClasesDePrueba::en)
                .run(argumentos.toArray(String[]::new));
    }

    /** canal abre un cliente sin cifrado hacia el puerto gRPC del monolito indicado */
    private static ManagedChannel canal(ConfigurableApplicationContext monolito) {
        return Grpc.newChannelBuilderForAddress("127.0.0.1",
                monolito.getBean(GrpcServerLifecycle.class).getPort(), InsecureChannelCredentials.create()).build();
    }

    /** crearBase crea la base lógica con los esquemas de los módulos */
    private static void crearBase() throws SQLException {
        try (Connection conexion = conexion(POSTGRES.getDatabaseName());
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE DATABASE " + BASE);
        }
        try (Connection conexion = conexion(BASE); Statement sentencia = conexion.createStatement()) {
            for (String modulo : ModulosDePersistencia.NOMBRES) {
                sentencia.execute("CREATE SCHEMA " + modulo);
            }
        }
    }

    /** conexion abre una conexión directa a una base del contenedor */
    private static Connection conexion(String base) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(5432) + "/" + base, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** esperandoBloqueo cuenta las consultas del monolito detenidas por un bloqueo */
    private static int esperandoBloqueo() {
        try (Connection conexion = conexion(BASE);
                Statement sentencia = conexion.createStatement();
                ResultSet filas = sentencia.executeQuery("SELECT count(*) FROM pg_stat_activity"
                        + " WHERE datname = current_database() AND wait_event_type = 'Lock'")) {
            filas.next();
            return filas.getInt(1);
        } catch (SQLException falla) {
            throw new IllegalStateException(falla);
        }
    }

    /** esperar repite la condición hasta que se cumple o pasan veinte segundos */
    private static void esperar(BooleanSupplier condicion) throws InterruptedException {
        long limite = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condicion.getAsBoolean()) {
            assertTrue(System.nanoTime() < limite, "la condición no se cumplió en 20 s");
            Thread.sleep(100);
        }
    }

    /** Serie es una línea de una métrica ya separada en etiquetas y valor */
    private record Serie(Map<String, String> etiquetas, double valor) {
    }
}
