package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.plataforma.Aplicacion;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;

/** PuertoDeMetricasTest arranca el monolito sobre PostgreSQL real y comprueba qué atiende el puerto HTTP y que el gRPC sigue igual */
@Testcontainers(disabledWithoutDocker = true)
class PuertoDeMetricasTest {

    /** POSTGRES es la base real, necesaria para que exista el pool de conexiones */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** HTTP es el cliente que consulta el puerto de métricas, sin credenciales */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** BASE es el nombre de la base lógica de la prueba */
    private static final String BASE = "metricas";

    /** POOL reconoce la serie de cualquier pool de Hikari sin depender de su nombre */
    private static final Pattern POOL = Pattern.compile(
            "(?m)^hikaricp_connections_active\\{[^}]*pool=\"[^\"]+\"[^}]*\\} ");

    /** contexto es el monolito con los dos puertos HTTP iguales */
    private static ConfigurableApplicationContext contexto;

    /** puertoDeMetricas es el puerto HTTP del contexto compartido */
    private static int puertoDeMetricas;

    /** arrancar prepara la base y levanta el monolito con los dos puertos HTTP iguales, como en producción */
    @BeforeAll
    static void arrancar() throws Exception {
        crearBase();
        puertoDeMetricas = puertoLibre();
        contexto = monolito("--server.port=" + puertoDeMetricas, "--management.server.port=" + puertoDeMetricas);
        assertEquals(ServingStatus.SERVING, esperarListo(contexto));
    }

    /** detener cierra la aplicación */
    @AfterAll
    static void detener() {
        if (contexto != null) {
            contexto.close();
        }
    }

    /** laRutaDeMetricasRespondeSinCredenciales verifica el formato de Prometheus, la JVM, el pool, que no hay observación automática de gRPC y que ninguna etiqueta se llama servicio */
    @Test
    void laRutaDeMetricasRespondeSinCredenciales() throws Exception {
        HttpResponse<String> respuesta = pedir(puertoDeMetricas, "/actuator/prometheus");

        assertEquals(200, respuesta.statusCode());
        String tipo = respuesta.headers().firstValue("Content-Type").orElseThrow();
        assertTrue(tipo.startsWith("text/plain") && tipo.contains("version=0.0.4"), tipo);
        assertTrue(respuesta.body().contains("# TYPE jvm_memory_used_bytes gauge"));
        assertTrue(respuesta.body().contains("# TYPE hikaricp_connections_active gauge"));
        assertTrue(POOL.matcher(respuesta.body()).find(), "no hay ningún pool de Hikari publicado");
        assertFalse(respuesta.body().contains("grpc_server_seconds"));
        assertFalse(Pattern.compile("[{,]servicio=\"").matcher(respuesta.body()).find());
        assertFalse(respuesta.body().contains("resilience4j_"), "con los dos destinos en proceso no hay circuitos");
        assertFalse(respuesta.body().contains("ticketera_resiliencia_bulkhead"));
    }

    /** cualquierOtraRutaResponde404 verifica que no hay otros endpoints ni rutas, y que ninguna pide credenciales */
    @Test
    void cualquierOtraRutaResponde404() throws Exception {
        for (String ruta : List.of("/", "/actuator", "/actuator/", "/actuator/health", "/actuator/health/liveness",
                "/actuator/info", "/actuator/metrics", "/actuator/env", "/actuator/prometheus/", "/error",
                "/favicon.ico", "/index.html", "/login", "/otra")) {
            assertEquals(404, pedir(puertoDeMetricas, ruta).statusCode(), ruta);
        }
    }

    /** elPuertoGrpcSigueAtendiendo verifica que el servicio público responde y sigue exigiendo token */
    @Test
    void elPuertoGrpcSigueAtendiendo() {
        ManagedChannel canal = canal(contexto.getBean(GrpcServerLifecycle.class).getPort());
        try {
            StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                    () -> InventarioServiceGrpc.newBlockingStub(canal)
                            .obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance()));
            assertEquals(Status.Code.UNAUTHENTICATED, falla.getStatus().getCode());
        } finally {
            canal.shutdownNow();
        }
    }

    /** dosContextosALaVezNoChocanEnNingunPuerto verifica que con server.port=0 cada uno abre un solo puerto HTTP propio */
    @Test
    void dosContextosALaVezNoChocanEnNingunPuerto() throws Exception {
        try (ConfigurableApplicationContext primero = monolito();
                ConfigurableApplicationContext segundo = monolito()) {
            List<Integer> puertos = new ArrayList<>();
            for (ConfigurableApplicationContext cada : List.of(primero, segundo)) {
                int http = cada.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
                assertEquals(http, cada.getEnvironment().getRequiredProperty("local.management.port", Integer.class));
                assertEquals(200, pedir(http, "/actuator/prometheus").statusCode());
                puertos.add(http);
                puertos.add(cada.getBean(GrpcServerLifecycle.class).getPort());
            }
            assertEquals(puertos.size(), puertos.stream().distinct().count(), puertos::toString);
            assertFalse(puertos.contains(8081), puertos::toString);
        }
    }

    /** laConfiguracionDelMonolitoUsaElPuerto8081 verifica los valores por defecto del archivo, sin variables de entorno */
    @Test
    void laConfiguracionDelMonolitoUsaElPuerto8081() throws IOException {
        MutablePropertySources fuentes = new MutablePropertySources();
        new YamlPropertySourceLoader().load("monolito", new ClassPathResource("application.yml"))
                .forEach(fuentes::addLast);
        PropertySourcesPropertyResolver archivo = new PropertySourcesPropertyResolver(fuentes);

        assertEquals("8081", archivo.getProperty("management.server.port"));
        assertEquals("8081", archivo.getProperty("server.port"));
        assertEquals("127.0.0.1", archivo.getProperty("server.address"));
    }

    /** monolito arranca la aplicación real con puertos libres y con Kafka, el registro y Redis cerrados */
    private static ConfigurableApplicationContext monolito(String... extra) {
        List<String> argumentos = new ArrayList<>(List.of(
                "--POSTGRES_HOST=" + POSTGRES.getHost(),
                "--POSTGRES_PUERTO=" + POSTGRES.getMappedPort(5432),
                "--POSTGRES_BASE=" + BASE,
                "--POSTGRES_USUARIO=" + POSTGRES.getUsername(),
                "--POSTGRES_CONTRASENA=" + POSTGRES.getPassword(),
                "--spring.grpc.server.port=0",
                "--spring.grpc.server.health.schedule.delay=0",
                "--spring.grpc.server.health.schedule.period=1",
                "--spring.data.redis.port=1",
                "--ticketera.eventos.intervalo=200ms",
                "--ticketera.eventos.tiempo-envio=1s",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1"));
        argumentos.addAll(List.of(extra));
        return new SpringApplicationBuilder(Aplicacion.class)
                .initializers(SinClasesDePrueba::en)
                .run(argumentos.toArray(String[]::new));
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

    /** esperarListo consulta la salud readiness por gRPC hasta que responde SERVING o pasan veinte segundos */
    private static ServingStatus esperarListo(ConfigurableApplicationContext monolito) throws InterruptedException {
        ManagedChannel canal = canal(monolito.getBean(GrpcServerLifecycle.class).getPort());
        HealthCheckRequest peticion = HealthCheckRequest.newBuilder().setService("readiness").build();
        ServingStatus estado = ServingStatus.UNKNOWN;
        try {
            long limite = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (estado != ServingStatus.SERVING && System.nanoTime() < limite) {
                try {
                    estado = HealthGrpc.newBlockingStub(canal).check(peticion).getStatus();
                } catch (StatusRuntimeException sinPublicar) {
                    assertEquals(Status.Code.NOT_FOUND, sinPublicar.getStatus().getCode());
                }
                Thread.sleep(100);
            }
        } finally {
            canal.shutdownNow();
        }
        return estado;
    }

    /** pedir hace un GET local, sin credenciales, al puerto y la ruta indicados */
    private static HttpResponse<String> pedir(int puerto, String ruta) throws IOException, InterruptedException {
        HttpRequest peticion = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + ruta))
                .timeout(Duration.ofSeconds(10))
                .build();
        return HTTP.send(peticion, HttpResponse.BodyHandlers.ofString());
    }

    /** puertoLibre devuelve un puerto local que estaba sin usar al pedirlo */
    private static int puertoLibre() throws IOException {
        try (ServerSocket libre = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return libre.getLocalPort();
        }
    }

    /** canal abre un cliente sin cifrado hacia un puerto local */
    private static ManagedChannel canal(int puerto) {
        return Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
    }
}
