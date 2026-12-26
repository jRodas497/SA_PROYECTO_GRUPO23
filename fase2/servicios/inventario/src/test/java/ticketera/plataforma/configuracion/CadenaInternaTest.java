package ticketera.plataforma.configuracion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.inventario.adaptador.grpc.ServicioDeInventarioInterno;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacion;
import ticketera.plataforma.observabilidad.InterceptorDeMetricas;
import ticketera.plataforma.observabilidad.InterceptorDeTrazas;
import ticketera.plataforma.resiliencia.InterceptorDeLimite;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.InventarioInternoServiceGrpc;

/** CadenaInternaTest comprueba con la cadena real del puerto interno el orden de sus interceptores y la salud */
class CadenaInternaTest {

    private final SimpleMeterRegistry registro = new SimpleMeterRegistry();
    private final CountDownLatch soltar = new CountDownLatch(1);
    private final AtomicInteger dentro = new AtomicInteger();
    private final ExecutorService hilos = Executors.newCachedThreadPool();
    private final HealthStatusManager salud = new HealthStatusManager();
    private final List<ListenableFuture<?>> retenidas = new ArrayList<>();
    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final OpenTelemetrySdk openTelemetry = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            .build();
    private InterceptorDeLimite limite;
    private Server servidor;
    private ManagedChannel canal;

    /** arrancar arma la cadena con un lugar, un servicio que retiene y la salud bajo el mismo límite */
    @BeforeEach
    void arrancar() throws IOException {
        limite = new InterceptorDeLimite(1, registro, ConfiguracionDeInventario.NOMBRE_LIMITE_INTERNO);
        GestionReservas gestion = new GestionReservas(null, null, null, Clock.systemUTC()) {
            /** confirmar cuenta la entrada y espera la señal de la prueba */
            @Override
            public ResultadoConfirmacion confirmar(UUID reservaId, UUID ordenId) {
                dentro.incrementAndGet();
                try {
                    soltar.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrumpida) {
                    Thread.currentThread().interrupt();
                } finally {
                    dentro.decrementAndGet();
                }
                return ResultadoConfirmacion.CONFIRMADA;
            }
        };
        InterceptorDeCorrelacion correlacion = new InterceptorDeCorrelacion();
        InterceptorDeMetricas metricas = new InterceptorDeMetricas(registro);
        InterceptorDeTrazas trazas = new InterceptorDeTrazas(openTelemetry);
        String nombre = "cadena-interna-" + UUID.randomUUID();
        servidor = InProcessServerBuilder.forName(nombre)
                .executor(hilos)
                .addService(ConfiguracionDeInventario.cadenaInterna(
                        new ServicioDeInventarioInterno(gestion), limite, correlacion, metricas, trazas))
                .addService(ConfiguracionDeInventario.cadenaInterna(
                        salud.getHealthService(), limite, correlacion, metricas, trazas))
                .build()
                .start();
        canal = InProcessChannelBuilder.forName(nombre).build();
    }

    /** detener libera las llamadas retenidas y cierra el canal y el servidor */
    @AfterEach
    void detener() {
        soltar.countDown();
        retenidas.forEach(llamada -> llamada.cancel(true));
        canal.shutdownNow();
        servidor.shutdownNow();
        openTelemetry.close();
        hilos.shutdownNow();
    }

    /** elRechazoPasaPorLaCorrelacionYLasMetricasYNoLlegaAlServicio verifica el orden real de la cadena */
    @Test
    void elRechazoPasaPorLaCorrelacionYLasMetricasYNoLlegaAlServicio() {
        retener();
        Metadata.Key<String> clave = Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);
        Metadata salida = new Metadata();
        salida.put(clave, "cadena-1");
        var cliente = InventarioInternoServiceGrpc.newBlockingStub(
                ClientInterceptors.intercept(canal, MetadataUtils.newAttachHeadersInterceptor(salida)));

        StatusRuntimeException rechazo = catchThrowableOfType(StatusRuntimeException.class,
                () -> cliente.confirmarReserva(confirmacion()));

        assertThat(rechazo.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(razonDe(rechazo)).isEqualTo("INVENTARIO_SATURADO");
        assertThat(rechazo.getTrailers().get(clave)).isEqualTo("cadena-1");
        assertThat(registro.find("grpc.server.handled").tag("grpc_code", "ResourceExhausted").counters())
                .hasSize(1);
        assertThat(dentro.get()).isEqualTo(1);
    }

    /** laLlamadaAdmitidaTambienPasaPorLaCorrelacionYLasMetricas verifica que el límite no las deja fuera */
    @Test
    void laLlamadaAdmitidaTambienPasaPorLaCorrelacionYLasMetricas() {
        soltar.countDown();
        Metadata.Key<String> clave = Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);
        Metadata salida = new Metadata();
        salida.put(clave, "cadena-2");
        AtomicReference<Metadata> cabeceras = new AtomicReference<>();
        AtomicReference<Metadata> finales = new AtomicReference<>();
        var cliente = InventarioInternoServiceGrpc.newBlockingStub(ClientInterceptors.intercept(canal,
                MetadataUtils.newAttachHeadersInterceptor(salida),
                MetadataUtils.newCaptureMetadataInterceptor(cabeceras, finales)));

        cliente.confirmarReserva(confirmacion());

        assertThat(cabeceras.get().get(clave)).isEqualTo("cadena-2");
        assertThat(registro.find("grpc.server.handled").tag("grpc_code", "OK").counters()).hasSize(1);
        assertThat(activas()).isZero();
    }

    /** laLlamadaInternaAbreUnSpanYLaSaludNo verifica que la traza también cubre el puerto interno, sin las sondas */
    @Test
    void laLlamadaInternaAbreUnSpanYLaSaludNo() {
        soltar.countDown();

        InventarioInternoServiceGrpc.newBlockingStub(canal).confirmarReserva(confirmacion());
        HealthGrpc.newBlockingStub(canal).check(HealthCheckRequest.getDefaultInstance());

        esperar(() -> !spans.getFinishedSpanItems().isEmpty());
        assertThat(spans.getFinishedSpanItems()).singleElement()
                .satisfies(span -> assertThat(span.getName())
                        .isEqualTo("ticketera.v1.InventarioInternoService/ConfirmarReserva"));
    }

    /** laSaludResponderConElLimiteLlenoYSinContarComoRechazo verifica la exención bajo la cadena interna */
    @Test
    void laSaludResponderConElLimiteLlenoYSinContarComoRechazo() {
        retener();

        HealthCheckResponse respuesta = HealthGrpc.newBlockingStub(canal)
                .check(HealthCheckRequest.getDefaultInstance());

        assertThat(respuesta.getStatus()).isEqualTo(HealthCheckResponse.ServingStatus.SERVING);
        assertThat(activas()).isEqualTo(1);
        assertThat(registro.find("grpc.server.handled").tag("grpc_code", "ResourceExhausted").counters()).isEmpty();
    }

    /** retener deja una confirmación dentro del límite y espera a que llegue al servicio */
    private void retener() {
        retenidas.add(InventarioInternoServiceGrpc.newFutureStub(canal).confirmarReserva(confirmacion()));
        esperar(() -> dentro.get() == 1);
    }

    /** activas lee cuántas llamadas tiene admitidas el límite de la cadena */
    private double activas() {
        return registro.get("ticketera.resiliencia.entrada.activas").gauge().value();
    }

    /** confirmacion arma una confirmación de reserva cualquiera */
    private static ConfirmarReservaRequest confirmacion() {
        return ConfirmarReservaRequest.newBuilder()
                .setReservaId(UUID.randomUUID().toString())
                .setOrdenId(UUID.randomUUID().toString())
                .build();
    }

    /** razonDe extrae la razón del ErrorInfo de una respuesta de error */
    private static String razonDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetailsList().get(0).unpack(ErrorInfo.class).getReason();
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError(ilegible);
        }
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
