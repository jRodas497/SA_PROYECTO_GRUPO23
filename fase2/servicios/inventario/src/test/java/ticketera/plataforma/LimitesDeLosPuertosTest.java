package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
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
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.resiliencia.InterceptorDeLimite;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ReservarAsientoRequest;

/** LimitesDeLosPuertosTest arranca la aplicación completa y comprueba que cada puerto aplica su propio límite */
class LimitesDeLosPuertosTest {

    /** DENTRO_INTERNO cuenta las confirmaciones que están dentro del servicio interno */
    private static final AtomicInteger DENTRO_INTERNO = new AtomicInteger();

    /** DENTRO_PUBLICO cuenta las consultas públicas que están dentro de la cadena, después del límite */
    private static final AtomicInteger DENTRO_PUBLICO = new AtomicInteger();
    private static volatile CountDownLatch soltar = new CountDownLatch(1);

    private static ConfigurableApplicationContext contexto;
    private static ManagedChannel publico;
    private static ManagedChannel interno;
    private static int puertoHttp;
    private final List<ListenableFuture<?>> retenidas = new ArrayList<>();

    /**
     * Retencion reemplaza la gestión de reservas y detiene en la cadena pública las consultas de disponibilidad; no
     * lleva anotación de configuración para que el escaneo de la aplicación no la aplique en las demás pruebas
     */
    static class Retencion {

        /** gestionQueRetiene bloquea la confirmación hasta que la prueba la suelta y responde rápido lo demás */
        @Bean
        @Primary
        GestionReservas gestionQueRetiene() {
            return new GestionReservas(null, null, null, Clock.systemUTC()) {
                /** confirmar cuenta la entrada, espera la señal y confirma */
                @Override
                public ResultadoConfirmacion confirmar(UUID reservaId, UUID ordenId) {
                    DENTRO_INTERNO.incrementAndGet();
                    try {
                        soltar.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException interrumpida) {
                        Thread.currentThread().interrupt();
                    } finally {
                        DENTRO_INTERNO.decrementAndGet();
                    }
                    return ResultadoConfirmacion.CONFIRMADA;
                }

                /** liberar responde de inmediato */
                @Override
                public ResultadoLiberacion liberar(UUID reservaId) {
                    return ResultadoLiberacion.LIBERADA;
                }
            };
        }

        /** retenerEnElPublico detiene después del límite las consultas de disponibilidad hasta la señal */
        @Bean
        @GlobalServerInterceptor
        @Order(InterceptorDeLimite.ORDEN + 1)
        ServerInterceptor retenerEnElPublico() {
            return new ServerInterceptor() {
                /** interceptCall cuenta la llamada y la detiene antes de seguir con la cadena */
                @Override
                public <S, R> ServerCall.Listener<S> interceptCall(ServerCall<S, R> llamada, Metadata cabeceras,
                        ServerCallHandler<S, R> siguiente) {
                    if (llamada.getMethodDescriptor().getBareMethodName().equals("ObtenerDisponibilidad")) {
                        DENTRO_PUBLICO.incrementAndGet();
                        try {
                            soltar.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException interrumpida) {
                            Thread.currentThread().interrupt();
                        } finally {
                            DENTRO_PUBLICO.decrementAndGet();
                        }
                    }
                    return siguiente.startCall(llamada, cabeceras);
                }
            };
        }
    }

    /** arrancar levanta la aplicación completa sin base, con un lugar por puerto y un solo puerto HTTP */
    @BeforeAll
    static void arrancar() throws IOException {
        try (ServerSocket libre = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            puertoHttp = libre.getLocalPort();
        }
        contexto = new SpringApplicationBuilder(Aplicacion.class, Retencion.class).run(
                "--spring.grpc.server.address=127.0.0.1",
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--ticketera.inventario.limite.publico.concurrentes=1",
                "--ticketera.inventario.limite.interno.concurrentes=1",
                "--server.port=" + puertoHttp,
                "--management.server.port=" + puertoHttp,
                "--POSTGRES_HOST=127.0.0.1",
                "--POSTGRES_PUERTO=1",
                "--POSTGRES_USUARIO=valor",
                "--POSTGRES_CONTRASENA=valor",
                "--POSTGRES_BASE=valor");
        publico = canal(contexto.getBean(GrpcServerLifecycle.class).getPort());
        interno = canal(contexto.getBean(ServidorInterno.class).puerto());
    }

    /** detener cierra los canales y la aplicación */
    @AfterAll
    static void detener() {
        soltar.countDown();
        publico.shutdownNow();
        interno.shutdownNow();
        contexto.close();
    }

    /** preparar crea la señal que mantiene retenidas las llamadas de la prueba */
    @BeforeEach
    void preparar() {
        soltar = new CountDownLatch(1);
    }

    /** liberar suelta las llamadas retenidas y espera a que los dos límites devuelvan todos sus lugares */
    @AfterEach
    void liberar() {
        soltar.countDown();
        retenidas.forEach(llamada -> llamada.cancel(true));
        retenidas.clear();
        esperar(() -> DENTRO_INTERNO.get() == 0 && DENTRO_PUBLICO.get() == 0);
        esperar(() -> activas("inventario-publico") == 0 && activas("inventario-interno") == 0);
    }

    /** elLimitePublicoFormaParteDeLaAplicacion verifica el bean, su valor y que rechaza en el puerto real */
    @Test
    void elLimitePublicoFormaParteDeLaAplicacion() {
        assertThat(contexto.getBeansOfType(InterceptorDeLimite.class)).hasSize(1);
        assertThat(medida("ticketera.resiliencia.entrada.limite", "inventario-publico")).isEqualTo(1);
        retenerPublico();

        StatusRuntimeException rechazo = catchThrowableOfType(StatusRuntimeException.class,
                () -> InventarioServiceGrpc.newBlockingStub(publico).obtenerDisponibilidad(consulta()));

        assertThat(rechazo.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(razonDe(rechazo)).isEqualTo("INVENTARIO_SATURADO");
    }

    /** elLimiteInternoSeAplicaEnElPuertoInterno verifica el rechazo, su id de correlación y su conteo */
    @Test
    void elLimiteInternoSeAplicaEnElPuertoInterno() {
        assertThat(medida("ticketera.resiliencia.entrada.limite", "inventario-interno")).isEqualTo(1);
        retenerInterno();
        Metadata.Key<String> clave = Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);
        Metadata salida = new Metadata();
        salida.put(clave, "interno-limite");
        var cliente = InventarioInternoServiceGrpc.newBlockingStub(
                ClientInterceptors.intercept(interno, MetadataUtils.newAttachHeadersInterceptor(salida)));
        double antes = rechazosContados("ticketera.v1.InventarioInternoService");

        StatusRuntimeException rechazo = catchThrowableOfType(StatusRuntimeException.class,
                () -> cliente.confirmarReserva(confirmacion()));

        assertThat(rechazo.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(razonDe(rechazo)).isEqualTo("INVENTARIO_SATURADO");
        assertThat(rechazo.getTrailers().get(clave)).isEqualTo("interno-limite");
        assertThat(rechazosContados("ticketera.v1.InventarioInternoService")).isEqualTo(antes + 1);
        assertThat(medida("ticketera.resiliencia.entrada.activas", "inventario-interno")).isEqualTo(1);
    }

    /** conElPuertoPublicoLlenoElInternoSigueAtendiendo verifica que cada puerto cuenta sus propias llamadas */
    @Test
    void conElPuertoPublicoLlenoElInternoSigueAtendiendo() {
        retenerPublico();

        var respuesta = InventarioInternoServiceGrpc.newBlockingStub(interno)
                .liberarReserva(LiberarReservaRequest.newBuilder().setReservaId(UUID.randomUUID().toString()).build());

        assertThat(respuesta).isNotNull();
        assertThat(medida("ticketera.resiliencia.entrada.activas", "inventario-publico")).isEqualTo(1);
        assertThat(medida("ticketera.resiliencia.entrada.activas", "inventario-interno")).isZero();
    }

    /** conElPuertoInternoLlenoElPublicoSigueAtendiendo verifica que el público pasa el límite y llega al token */
    @Test
    void conElPuertoInternoLlenoElPublicoSigueAtendiendo() {
        retenerInterno();

        StatusRuntimeException sinToken = catchThrowableOfType(StatusRuntimeException.class,
                () -> InventarioServiceGrpc.newBlockingStub(publico)
                        .withDeadlineAfter(10, TimeUnit.SECONDS)
                        .reservarAsiento(ReservarAsientoRequest.getDefaultInstance()));

        assertThat(sinToken.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(medida("ticketera.resiliencia.entrada.activas", "inventario-publico")).isZero();
        assertThat(medida("ticketera.resiliencia.entrada.activas", "inventario-interno")).isEqualTo(1);
    }

    /** laSaludDelPuertoPublicoResponderConElLimiteLleno verifica la exención de la sonda en la aplicación completa */
    @Test
    void laSaludDelPuertoPublicoResponderConElLimiteLleno() {
        retenerPublico();

        var respuesta = HealthGrpc.newBlockingStub(publico)
                .check(HealthCheckRequest.getDefaultInstance());

        assertThat(respuesta.getStatus()).isEqualTo(HealthCheckResponse.ServingStatus.SERVING);
    }

    /** lasSeriesDeLimiteSalenPorElPuertoDeGestionConSusNombres verifica los nombres que ve Prometheus */
    @Test
    void lasSeriesDeLimiteSalenPorElPuertoDeGestionConSusNombres() throws Exception {
        HttpResponse<String> respuesta = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puertoHttp + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(respuesta.statusCode()).isEqualTo(200);
        assertThat(respuesta.body())
                .contains("ticketera_resiliencia_entrada_limite{name=\"inventario-publico\"")
                .contains("ticketera_resiliencia_entrada_limite{name=\"inventario-interno\"")
                .contains("ticketera_resiliencia_entrada_activas{name=\"inventario-publico\"")
                .contains("ticketera_resiliencia_entrada_activas{name=\"inventario-interno\"")
                .contains("ticketera_resiliencia_entrada_rechazos_total{name=\"inventario-publico\"")
                .contains("ticketera_resiliencia_entrada_rechazos_total{name=\"inventario-interno\"");
    }

    /** retenerPublico deja una consulta pública dentro del límite y espera a que llegue a la cadena */
    private void retenerPublico() {
        retenidas.add(InventarioServiceGrpc.newFutureStub(publico).obtenerDisponibilidad(consulta()));
        esperar(() -> DENTRO_PUBLICO.get() == 1);
    }

    /** retenerInterno deja una confirmación dentro del límite interno y espera a que llegue al servicio */
    private void retenerInterno() {
        ListenableFuture<ConfirmarReservaResponse> llamada =
                InventarioInternoServiceGrpc.newFutureStub(interno).confirmarReserva(confirmacion());
        retenidas.add(llamada);
        esperar(() -> DENTRO_INTERNO.get() == 1);
    }

    /** medida lee el valor de un gauge del límite con la etiqueta name indicada */
    private static double medida(String serie, String nombre) {
        return contexto.getBean(MeterRegistry.class).get(serie).tag("name", nombre).gauge().value();
    }

    /** activas lee cuántas llamadas tiene admitidas el límite con la etiqueta name indicada */
    private static double activas(String nombre) {
        return medida("ticketera.resiliencia.entrada.activas", nombre);
    }

    /** rechazosContados suma las llamadas de un servicio que grpc_server_handled cuenta como ResourceExhausted */
    private static double rechazosContados(String servicio) {
        return contexto.getBean(MeterRegistry.class).find("grpc.server.handled")
                .tag("grpc_service", servicio).tag("grpc_code", "ResourceExhausted").counters().stream()
                .mapToDouble(contador -> contador.count()).sum();
    }

    /** razonDe extrae la razón del ErrorInfo de una respuesta de error */
    private static String razonDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetailsList().get(0).unpack(ErrorInfo.class).getReason();
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError(ilegible);
        }
    }

    /** consulta arma una consulta de disponibilidad cualquiera */
    private static ObtenerDisponibilidadRequest consulta() {
        return ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento").build();
    }

    /** confirmacion arma una confirmación de reserva cualquiera */
    private static ConfirmarReservaRequest confirmacion() {
        return ConfirmarReservaRequest.newBuilder()
                .setReservaId(UUID.randomUUID().toString())
                .setOrdenId(UUID.randomUUID().toString())
                .build();
    }

    /** canal abre un cliente sin cifrado hacia un puerto local */
    private static ManagedChannel canal(int puerto) {
        return Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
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
