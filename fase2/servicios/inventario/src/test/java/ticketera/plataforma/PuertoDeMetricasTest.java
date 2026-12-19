package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
import ticketera.plataforma.configuracion.BaseDePrueba;
import ticketera.plataforma.configuracion.ModoDeMigracion;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerReservaVigenteRequest;

/** PuertoDeMetricasTest arranca el servicio sobre PostgreSQL real y comprueba qué atiende el puerto HTTP y que los puertos gRPC siguen igual */
@Testcontainers(disabledWithoutDocker = true)
class PuertoDeMetricasTest {

    /** POSTGRES es la base real, necesaria para que exista el pool de conexiones */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** HTTP es el cliente que consulta el puerto de métricas */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** base es la base lógica ya migrada que comparten los contextos de la prueba */
    private static BaseDePrueba base;

    /** contexto es el servicio con los dos puertos HTTP iguales */
    private static ConfigurableApplicationContext contexto;

    /** puertoDeMetricas es el puerto HTTP del contexto compartido */
    private static int puertoDeMetricas;

    /** arrancar migra una base y levanta el servicio con los dos puertos HTTP iguales, como en producción */
    @BeforeAll
    static void arrancar() throws Exception {
        base = BaseDePrueba.nueva(POSTGRES, "metricas", true);
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();
        puertoDeMetricas = puertoLibre();
        contexto = servicio("--server.port=" + puertoDeMetricas, "--management.server.port=" + puertoDeMetricas);
        assertThat(esperarListo(contexto)).isEqualTo(ServingStatus.SERVING);
    }

    /** detener cierra la aplicación */
    @AfterAll
    static void detener() {
        if (contexto != null) {
            contexto.close();
        }
    }

    /** laRutaDeMetricasPublicaLaJvmYElPool verifica el formato de texto de Prometheus y que no hay observación automática de gRPC */
    @Test
    void laRutaDeMetricasPublicaLaJvmYElPool() throws Exception {
        HttpResponse<String> respuesta = pedir(puertoDeMetricas, "/actuator/prometheus");

        assertThat(respuesta.statusCode()).isEqualTo(200);
        assertThat(respuesta.headers().firstValue("Content-Type").orElseThrow())
                .startsWith("text/plain")
                .contains("version=0.0.4");
        assertThat(respuesta.body())
                .contains("# TYPE jvm_memory_used_bytes gauge")
                .contains("# TYPE hikaricp_connections_active gauge")
                .doesNotContain("grpc_server_seconds");
    }

    /** cualquierOtraRutaResponde404 verifica que no hay otros endpoints de Actuator ni otras rutas */
    @Test
    void cualquierOtraRutaResponde404() throws Exception {
        for (String ruta : List.of("/", "/actuator", "/actuator/", "/actuator/health", "/actuator/health/liveness",
                "/actuator/info", "/actuator/metrics", "/actuator/env", "/actuator/prometheus/", "/error",
                "/favicon.ico", "/index.html", "/otra")) {
            assertThat(pedir(puertoDeMetricas, ruta).statusCode()).as(ruta).isEqualTo(404);
        }
    }

    /** losPuertosGrpcSiguenAtendiendo verifica el puerto público con su exigencia de token y el interno */
    @Test
    void losPuertosGrpcSiguenAtendiendo() {
        ManagedChannel publico = canal(contexto.getBean(GrpcServerLifecycle.class).getPort());
        ManagedChannel interno = canal(contexto.getBean(ServidorInterno.class).puerto());
        try {
            assertThatThrownBy(() -> InventarioServiceGrpc.newBlockingStub(publico)
                    .obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                            assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));
            assertThatThrownBy(() -> InventarioInternoServiceGrpc.newBlockingStub(interno)
                    .obtenerReservaVigente(ObtenerReservaVigenteRequest.getDefaultInstance()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                            assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        } finally {
            publico.shutdownNow();
            interno.shutdownNow();
        }
    }

    /** dosContextosALaVezNoChocanEnNingunPuerto verifica que con server.port=0 cada uno abre un solo puerto HTTP propio */
    @Test
    void dosContextosALaVezNoChocanEnNingunPuerto() throws Exception {
        try (ConfigurableApplicationContext primero = servicio();
                ConfigurableApplicationContext segundo = servicio()) {
            List<Integer> puertos = new ArrayList<>();
            for (ConfigurableApplicationContext cada : List.of(primero, segundo)) {
                int http = cada.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
                assertThat(cada.getEnvironment().getRequiredProperty("local.management.port", Integer.class))
                        .isEqualTo(http);
                assertThat(pedir(http, "/actuator/prometheus").statusCode()).isEqualTo(200);
                puertos.add(http);
                puertos.add(cada.getBean(GrpcServerLifecycle.class).getPort());
                puertos.add(cada.getBean(ServidorInterno.class).puerto());
            }
            assertThat(puertos).doesNotHaveDuplicates().doesNotContain(8081);
        }
    }

    /** laConfiguracionDelServicioUsaElPuerto8081 verifica los valores por defecto del archivo, sin variables de entorno */
    @Test
    void laConfiguracionDelServicioUsaElPuerto8081() throws IOException {
        MutablePropertySources fuentes = new MutablePropertySources();
        new YamlPropertySourceLoader().load("servicio", new ClassPathResource("application.yml"))
                .forEach(fuentes::addLast);
        PropertySourcesPropertyResolver archivo = new PropertySourcesPropertyResolver(fuentes);

        assertThat(archivo.getProperty("management.server.port")).isEqualTo("8081");
        assertThat(archivo.getProperty("server.port")).isEqualTo("8081");
        assertThat(archivo.getProperty("server.address")).isEqualTo("127.0.0.1");
    }

    /** servicio arranca la aplicación con los puertos gRPC libres y con Kafka y el registro de esquemas cerrados */
    private static ConfigurableApplicationContext servicio(String... extras) {
        List<String> argumentos = new ArrayList<>(List.of(
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--spring.grpc.server.health.schedule.delay=0",
                "--spring.grpc.server.health.schedule.period=1",
                "--ticketera.eventos.intervalo=200ms",
                "--ticketera.eventos.tiempo-envio=1s",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1"));
        argumentos.addAll(List.of(extras));
        return new SpringApplicationBuilder(Aplicacion.class).run(base.argumentos(argumentos.toArray(String[]::new)));
    }

    /** esperarListo consulta la salud readiness por el puerto público hasta que responde SERVING o pasan veinte segundos */
    private static ServingStatus esperarListo(ConfigurableApplicationContext servicio) throws InterruptedException {
        ManagedChannel canal = canal(servicio.getBean(GrpcServerLifecycle.class).getPort());
        HealthCheckRequest peticion = HealthCheckRequest.newBuilder().setService("readiness").build();
        ServingStatus estado = ServingStatus.UNKNOWN;
        try {
            long limite = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (estado != ServingStatus.SERVING && System.nanoTime() < limite) {
                try {
                    estado = HealthGrpc.newBlockingStub(canal).check(peticion).getStatus();
                } catch (StatusRuntimeException sinPublicar) {
                    assertThat(sinPublicar.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND);
                }
                Thread.sleep(100);
            }
        } finally {
            canal.shutdownNow();
        }
        return estado;
    }

    /** pedir hace un GET local al puerto y la ruta indicados */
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
