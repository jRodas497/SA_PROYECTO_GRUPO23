package ticketera.plataforma.resiliencia;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.common.util.concurrent.ListenableFuture;
import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.ClientInterceptors;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;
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
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import ticketera.plataforma.observabilidad.ConfiguracionDeObservabilidad;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.seguridad.ConfiguracionDeSeguridad;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;

/** LimiteEnElPuertoPublicoTest comprueba con un servidor de red real el límite del puerto público y su orden */
class LimiteEnElPuertoPublicoTest {

    /** LLAVE es la llave con que el emisor de prueba firma los tokens */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("limite");

    /** LIMITE es el máximo de llamadas simultáneas con que arranca la aplicación de prueba */
    private static final int LIMITE = 2;

    /** DENTRO cuenta las llamadas que están dentro del servicio de prueba */
    private static final AtomicInteger DENTRO = new AtomicInteger();
    private static volatile CountDownLatch soltar = new CountDownLatch(1);

    private static EmisorDePrueba emisor;
    private static ConfigurableApplicationContext contexto;
    private static ManagedChannel canal;
    private final List<ListenableFuture<ObtenerDisponibilidadResponse>> retenidas = new ArrayList<>();

    /** Aplicacion ensambla el límite con la correlación, las métricas y la seguridad, y un servicio que retiene */
    @EnableAutoConfiguration
    @Import({ConfiguracionDeLimite.class, ConfiguracionDeObservabilidad.class, ConfiguracionDeSeguridad.class})
    static class Aplicacion {

        /** inventario cuenta las llamadas que entran y las retiene hasta que la prueba las suelta */
        @Bean
        InventarioServiceGrpc.InventarioServiceImplBase inventario() {
            return new InventarioServiceGrpc.InventarioServiceImplBase() {
                /** obtenerDisponibilidad espera la señal de la prueba y responde vacío */
                @Override
                public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
                        StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
                    DENTRO.incrementAndGet();
                    try {
                        soltar.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException interrumpida) {
                        Thread.currentThread().interrupt();
                    } finally {
                        DENTRO.decrementAndGet();
                    }
                    respuesta.onNext(ObtenerDisponibilidadResponse.getDefaultInstance());
                    respuesta.onCompleted();
                }
            };
        }
    }

    /** arrancar levanta el emisor de prueba y la aplicación con un servidor de red en un puerto libre */
    @BeforeAll
    static void arrancar() {
        emisor = new EmisorDePrueba(LLAVE);
        contexto = new SpringApplicationBuilder(Aplicacion.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.grpc.server.address=127.0.0.1",
                        "--spring.grpc.server.port=0",
                        "--ticketera.inventario.limite.publico.concurrentes=" + LIMITE,
                        "--ticketera.seguridad.emisor=" + emisor.propiedades().emisor(),
                        "--ticketera.seguridad.jwks-uri=" + emisor.propiedades().jwksUri(),
                        "--ticketera.seguridad.audiencia=" + emisor.propiedades().audiencia(),
                        "--spring.main.banner-mode=off",
                        "--spring.grpc.server.health.services.validate-membership=false",
                        "--spring.autoconfigure.exclude="
                                + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration");
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1", contexto.getBean(GrpcServerLifecycle.class).getPort(),
                InsecureChannelCredentials.create()).build();
    }

    /** detener cierra el canal, la aplicación y el emisor */
    @AfterAll
    static void detener() {
        soltar.countDown();
        canal.shutdownNow();
        contexto.close();
        emisor.close();
    }

    /** preparar crea la señal que mantiene retenidas las llamadas de la prueba */
    @BeforeEach
    void preparar() {
        soltar = new CountDownLatch(1);
    }

    /** liberar suelta las llamadas retenidas y espera a que el servidor devuelva todos sus lugares */
    @AfterEach
    void liberar() {
        soltar.countDown();
        retenidas.forEach(llamada -> llamada.cancel(true));
        retenidas.clear();
        esperar(() -> DENTRO.get() == 0);
        esperar(() -> activas() == 0);
    }

    /** conElLimiteLlenoElRechazoLlegaAntesQueLaSeguridad verifica que sin token se rechaza por saturación */
    @Test
    void conElLimiteLlenoElRechazoLlegaAntesQueLaSeguridad() {
        StatusRuntimeException sinLugarNiToken = catchThrowableOfType(StatusRuntimeException.class,
                () -> InventarioServiceGrpc.newBlockingStub(canal).obtenerDisponibilidad(peticion()));
        assertThat(sinLugarNiToken.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);

        retener(LIMITE);
        StatusRuntimeException saturada = catchThrowableOfType(StatusRuntimeException.class,
                () -> InventarioServiceGrpc.newBlockingStub(canal).obtenerDisponibilidad(peticion()));

        assertThat(saturada.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    }

    /** elRechazoLlevaElIdDeCorrelacionYQuedaContado verifica el trailer y la serie grpc_server_handled */
    @Test
    void elRechazoLlevaElIdDeCorrelacionYQuedaContado() {
        retener(LIMITE);
        Metadata.Key<String> clave = Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);
        Metadata salida = new Metadata();
        salida.put(clave, "limite-1");
        var cliente = InventarioServiceGrpc.newBlockingStub(
                ClientInterceptors.intercept(canal, MetadataUtils.newAttachHeadersInterceptor(salida)));
        double antes = rechazosContados();

        StatusRuntimeException saturada = catchThrowableOfType(StatusRuntimeException.class,
                () -> cliente.obtenerDisponibilidad(peticion()));

        assertThat(saturada.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(saturada.getTrailers().get(clave)).isEqualTo("limite-1");
        assertThat(rechazosContados()).isEqualTo(antes + 1);
    }

    /** laSaludResponderAunqueElLimiteEsteLleno verifica que la sonda atraviesa la cadena sin token ni lugar */
    @Test
    void laSaludResponderAunqueElLimiteEsteLleno() {
        retener(LIMITE);

        HealthCheckResponse respuesta = HealthGrpc.newBlockingStub(canal)
                .check(HealthCheckRequest.getDefaultInstance());

        assertThat(respuesta.getStatus()).isEqualTo(HealthCheckResponse.ServingStatus.SERVING);
        assertThat(activas()).isEqualTo(LIMITE);
    }

    /** retener abre la cantidad de llamadas indicada con un token válido y espera a que entren al servicio */
    private void retener(int cantidad) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos("comprador")));
        var cliente = InventarioServiceGrpc.newFutureStub(
                ClientInterceptors.intercept(canal, MetadataUtils.newAttachHeadersInterceptor(cabeceras)));
        for (int i = 0; i < cantidad; i++) {
            retenidas.add(cliente.obtenerDisponibilidad(peticion()));
        }
        esperar(() -> DENTRO.get() == cantidad);
    }

    /** activas lee cuántas llamadas tiene admitidas el límite del puerto público */
    private static double activas() {
        return contexto.getBean(MeterRegistry.class)
                .get("ticketera.resiliencia.entrada.activas").tag("name", "inventario-publico").gauge().value();
    }

    /** rechazosContados lee las llamadas que grpc_server_handled cuenta como ResourceExhausted */
    private static double rechazosContados() {
        return contexto.getBean(MeterRegistry.class).find("grpc.server.handled")
                .tag("grpc_code", "ResourceExhausted").counters().stream()
                .mapToDouble(contador -> contador.count()).sum();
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

    /** peticion arma una consulta de disponibilidad cualquiera */
    private static ObtenerDisponibilidadRequest peticion() {
        return ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento").build();
    }
}
