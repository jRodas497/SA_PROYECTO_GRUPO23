package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ListenableFuture;
import io.grpc.ClientInterceptors;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.resiliencia.InterceptorDeLimite;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.ConsultarOrdenRequest;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ListarEventosRequest;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.OrdenesServiceGrpc;

/** LimiteEnLaAplicacionCompletaTest arranca el monolito entero y comprueba el límite del puerto gRPC público real */
@Testcontainers(disabledWithoutDocker = true)
class LimiteEnLaAplicacionCompletaTest {

    /** POSTGRES es la base real, necesaria para que el monolito arranque con su pool de conexiones */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** BASE es el nombre de la base lógica de la prueba */
    private static final String BASE = "limite";

    /** LIMITE es el máximo de llamadas simultáneas con que arranca el monolito de la prueba */
    private static final int LIMITE = 2;

    /** RETENER es la cabecera con la que una llamada pide quedarse detenida dentro de la cadena */
    private static final Metadata.Key<String> RETENER =
            Metadata.Key.of("x-retener", Metadata.ASCII_STRING_MARSHALLER);

    /** LISTA pregunta por la salud readiness, que exige la base de datos */
    private static final HealthCheckRequest LISTA = HealthCheckRequest.newBuilder().setService("readiness").build();

    /** DENTRO cuenta las llamadas detenidas dentro de la cadena, después del límite */
    private static final AtomicInteger DENTRO = new AtomicInteger();
    private static volatile CountDownLatch soltar = new CountDownLatch(1);

    private static ConfigurableApplicationContext contexto;
    private static ManagedChannel canal;
    private static int puertoHttp;
    private final List<ListenableFuture<?>> retenidas = new ArrayList<>();

    /**
     * Retencion detiene después del límite las llamadas que lo piden; no lleva anotación de configuración, para que
     * el escaneo no la aplique en otras pruebas, y se pasa como fuente
     */
    static class Retencion {

        /** retenerLlamadas detiene la llamada con la cabecera de la prueba hasta que se suelta la señal */
        @Bean
        @GlobalServerInterceptor
        @Order(InterceptorDeLimite.ORDEN + 1)
        ServerInterceptor retenerLlamadas() {
            return new ServerInterceptor() {
                /** interceptCall cuenta la llamada que lo pide y la detiene antes de seguir con la cadena */
                @Override
                public <S, R> ServerCall.Listener<S> interceptCall(ServerCall<S, R> llamada, Metadata cabeceras,
                        ServerCallHandler<S, R> siguiente) {
                    if (cabeceras.containsKey(RETENER)) {
                        DENTRO.incrementAndGet();
                        try {
                            soltar.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException interrumpida) {
                            Thread.currentThread().interrupt();
                        } finally {
                            DENTRO.decrementAndGet();
                        }
                    }
                    return siguiente.startCall(llamada, cabeceras);
                }
            };
        }
    }

    /** arrancar prepara la base y levanta el monolito real con un límite de dos llamadas */
    @BeforeAll
    static void arrancar() throws Exception {
        try (Connection conexion = conexion(POSTGRES.getDatabaseName());
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE DATABASE " + BASE);
        }
        try (Connection conexion = conexion(BASE); Statement sentencia = conexion.createStatement()) {
            for (String modulo : ModulosDePersistencia.NOMBRES) {
                sentencia.execute("CREATE SCHEMA " + modulo);
            }
        }
        try (ServerSocket libre = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            puertoHttp = libre.getLocalPort();
        }
        contexto = new SpringApplicationBuilder(Aplicacion.class, Retencion.class)
                .initializers(SinClasesDePrueba::en)
                .run("--POSTGRES_HOST=" + POSTGRES.getHost(),
                        "--POSTGRES_PUERTO=" + POSTGRES.getMappedPort(5432),
                        "--POSTGRES_BASE=" + BASE,
                        "--POSTGRES_USUARIO=" + POSTGRES.getUsername(),
                        "--POSTGRES_CONTRASENA=" + POSTGRES.getPassword(),
                        "--spring.grpc.server.port=0",
                        "--spring.grpc.server.health.schedule.delay=0",
                        "--spring.grpc.server.health.schedule.period=1",
                        "--spring.data.redis.port=1",
                        "--ticketera.entrada.concurrentes=" + LIMITE,
                        "--ticketera.eventos.intervalo=200ms",
                        "--ticketera.eventos.tiempo-envio=1s",
                        "--ticketera.eventos.servidores=127.0.0.1:1",
                        "--ticketera.eventos.registro-url=http://127.0.0.1:1",
                        "--server.port=" + puertoHttp,
                        "--management.server.port=" + puertoHttp);
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1", contexto.getBean(GrpcServerLifecycle.class).getPort(),
                InsecureChannelCredentials.create()).build();
        esperarListo();
    }

    /** detener cierra el canal y la aplicación */
    @AfterAll
    static void detener() {
        soltar.countDown();
        canal.shutdownNow();
        contexto.close();
    }

    /** preparar crea la señal que mantiene detenidas las llamadas de la prueba */
    @BeforeEach
    void preparar() {
        soltar = new CountDownLatch(1);
    }

    /** liberar suelta las llamadas detenidas y espera a que el límite devuelva todos sus lugares */
    @AfterEach
    void liberar() {
        soltar.countDown();
        retenidas.forEach(llamada -> llamada.cancel(true));
        retenidas.clear();
        esperar(() -> DENTRO.get() == 0);
        esperar(() -> medida("ticketera.resiliencia.entrada.activas") == 0);
    }

    /** elLimiteFormaParteDeLaAplicacionCompleta verifica el bean único y el valor configurado */
    @Test
    void elLimiteFormaParteDeLaAplicacionCompleta() {
        assertEquals(1, contexto.getBeansOfType(InterceptorDeLimite.class).size());
        assertEquals(LIMITE, medida("ticketera.resiliencia.entrada.limite"));
    }

    /** unSoloContadorCubreOrdenesCatalogoEInventarioYElPuertoRealRechaza verifica el rechazo con el puerto lleno */
    @Test
    void unSoloContadorCubreOrdenesCatalogoEInventarioYElPuertoRealRechaza() {
        retenerCatalogoEInventario();
        Metadata.Key<String> clave = Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);
        Metadata salida = new Metadata();
        salida.put(clave, "monolito-limite");
        var ordenes = OrdenesServiceGrpc.newBlockingStub(
                ClientInterceptors.intercept(canal, MetadataUtils.newAttachHeadersInterceptor(salida)));
        double antes = rechazosContados();

        StatusRuntimeException rechazo = assertThrows(StatusRuntimeException.class,
                () -> ordenes.consultarOrden(ConsultarOrdenRequest.getDefaultInstance()));

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, rechazo.getStatus().getCode());
        assertEquals(ErroresGrpc.MONOLITO_SATURADO, ErroresGrpc.razon(rechazo));
        assertEquals("monolito-limite", rechazo.getTrailers().get(clave));
        assertEquals(antes + 1, rechazosContados());
        assertEquals(LIMITE, medida("ticketera.resiliencia.entrada.activas"));
    }

    /** conLugarLibreLaLlamadaLlegaALaSeguridad verifica que el rechazo termina al devolverse los lugares */
    @Test
    void conLugarLibreLaLlamadaLlegaALaSeguridad() {
        retenerCatalogoEInventario();
        soltar.countDown();
        esperar(() -> medida("ticketera.resiliencia.entrada.activas") == 0);

        StatusRuntimeException sinToken = assertThrows(StatusRuntimeException.class,
                () -> OrdenesServiceGrpc.newBlockingStub(canal)
                        .consultarOrden(ConsultarOrdenRequest.getDefaultInstance()));

        assertEquals(Status.Code.UNAUTHENTICATED, sinToken.getStatus().getCode());
    }

    /** laSaludResponderConElLimiteLleno verifica que la sonda atraviesa la cadena sin lugar ni token */
    @Test
    void laSaludResponderConElLimiteLleno() {
        retenerCatalogoEInventario();

        HealthCheckResponse respuesta = HealthGrpc.newBlockingStub(canal).check(LISTA);

        assertEquals(HealthCheckResponse.ServingStatus.SERVING, respuesta.getStatus());
        assertEquals(LIMITE, medida("ticketera.resiliencia.entrada.activas"));
    }

    /** lasTresSeriesSalenPorElPuertoDeGestionConElNombreDelPuerto verifica lo que ve Prometheus */
    @Test
    void lasTresSeriesSalenPorElPuertoDeGestionConElNombreDelPuerto() throws Exception {
        HttpResponse<String> respuesta = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puertoHttp + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, respuesta.statusCode());
        for (String serie : List.of("ticketera_resiliencia_entrada_limite",
                "ticketera_resiliencia_entrada_activas", "ticketera_resiliencia_entrada_rechazos_total")) {
            assertTrue(respuesta.body().contains(serie + "{name=\"monolito-publico\"}"), serie);
        }
    }

    /** retenerCatalogoEInventario deja dentro del límite una consulta de catálogo y una de Inventario en proceso */
    private void retenerCatalogoEInventario() {
        Metadata cabeceras = new Metadata();
        cabeceras.put(RETENER, "si");
        var conCabecera = MetadataUtils.newAttachHeadersInterceptor(cabeceras);
        retenidas.add(CatalogoServiceGrpc.newFutureStub(ClientInterceptors.intercept(canal, conCabecera))
                .listarEventos(ListarEventosRequest.getDefaultInstance()));
        retenidas.add(InventarioServiceGrpc.newFutureStub(ClientInterceptors.intercept(canal, conCabecera))
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance()));
        esperar(() -> DENTRO.get() == LIMITE);
    }

    /** medida lee el valor de la serie del límite del puerto público con la etiqueta name del monolito */
    private static double medida(String serie) {
        return contexto.getBean(MeterRegistry.class).get(serie).tag("name", "monolito-publico").gauge().value();
    }

    /** rechazosContados suma las llamadas que grpc_server_handled cuenta como ResourceExhausted */
    private static double rechazosContados() {
        return contexto.getBean(MeterRegistry.class).find("grpc.server.handled")
                .tag("grpc_code", "ResourceExhausted").counters().stream()
                .mapToDouble(contador -> contador.count()).sum();
    }

    /** esperarListo consulta la salud readiness hasta que responde SERVING, hasta veinte segundos */
    private static void esperarListo() throws InterruptedException {
        long limiteDeTiempo = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        HealthCheckResponse.ServingStatus estado = HealthCheckResponse.ServingStatus.UNKNOWN;
        while (estado != HealthCheckResponse.ServingStatus.SERVING && System.nanoTime() < limiteDeTiempo) {
            try {
                estado = HealthGrpc.newBlockingStub(canal).check(LISTA).getStatus();
            } catch (StatusRuntimeException sinPublicar) {
                assertEquals(Status.Code.NOT_FOUND, sinPublicar.getStatus().getCode());
            }
            Thread.sleep(100);
        }
        assertEquals(HealthCheckResponse.ServingStatus.SERVING, estado);
    }

    /** conexion abre una conexión directa a una base del contenedor */
    private static Connection conexion(String base) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(5432) + "/" + base, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** esperar vuelve cuando se cumple la condición y falla si no ocurre en cinco segundos */
    private static void esperar(BooleanSupplier condicion) {
        long limiteDeTiempo = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condicion.getAsBoolean()) {
            if (System.nanoTime() > limiteDeTiempo) {
                throw new AssertionError("La condición no se cumplió a tiempo");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException interrumpida) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrumpida);
            }
        }
    }
}
