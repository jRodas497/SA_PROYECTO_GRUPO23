package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import ticketera.plataforma.configuracion.VariablesFaltantesException;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.PropiedadesDeSeguridad;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;

/** ArranqueDelContextoTest arranca el servicio sin base de datos y llama por el puerto público */
class ArranqueDelContextoTest {

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    /** emisor publica el JWKS local con el que se validan los tokens de la prueba */
    private static EmisorDePrueba emisor;

    /** contexto es la aplicación completa, apuntada a un puerto donde no hay ninguna base */
    private static ConfigurableApplicationContext contexto;

    /** canal es el cliente del puerto público */
    private static ManagedChannel canal;

    /** arrancar levanta la aplicación en un puerto libre y abre el canal hacia él */
    @BeforeAll
    static void arrancar() {
        emisor = new EmisorDePrueba(LLAVE);
        PropiedadesDeSeguridad seguridad = emisor.propiedades();
        contexto = new SpringApplicationBuilder(Aplicacion.class).run(argumentos(
                "--ticketera.seguridad.emisor=" + seguridad.emisor(),
                "--ticketera.seguridad.jwks-uri=" + seguridad.jwksUri(),
                "--ticketera.seguridad.audiencia=" + seguridad.audiencia(),
                "--ticketera.seguridad.jwks-tiempo-limite=2s"));
        int puerto = contexto.getBean(GrpcServerLifecycle.class).getPort();
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
    }

    /** detener cierra el canal, la aplicación y el emisor */
    @AfterAll
    static void detener() {
        canal.shutdownNow();
        contexto.close();
        emisor.close();
    }

    /** livenessRespondeSinBase verifica que la sonda de vida no depende de PostgreSQL */
    @Test
    void livenessRespondeSinBase() {
        assertThat(esperarEstado("liveness", ServingStatus.SERVING)).isEqualTo(ServingStatus.SERVING);
    }

    /** readinessNoSirveSinBase verifica que la sonda de disponibilidad depende de PostgreSQL */
    @Test
    void readinessNoSirveSinBase() {
        assertThat(esperarEstado("readiness", ServingStatus.NOT_SERVING)).isEqualTo(ServingStatus.NOT_SERVING);
    }

    /** elServicioExigeTokenEnElPuertoPublico verifica que, a diferencia de la salud, Inventario rechaza una llamada anónima */
    @Test
    void elServicioExigeTokenEnElPuertoPublico() {
        assertThatThrownBy(() -> InventarioServiceGrpc.newBlockingStub(canal)
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));
    }

    /** sinBaseInventarioRespondeBaseNoDisponible verifica el error que recibe un comprador con token válido */
    @Test
    void sinBaseInventarioRespondeBaseNoDisponible() {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos("comprador")));

        assertThatThrownBy(() -> InventarioServiceGrpc.newBlockingStub(canal)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras))
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento-1").build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, falla -> {
                    assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                    assertThat(StatusProto.fromThrowable(falla).getDetails(0).toString())
                            .contains("BASE_NO_DISPONIBLE");
                });
    }

    /** sinLasVariablesDeLaBaseElArranqueFalla verifica que el fallo nombra la variable ausente */
    @Test
    void sinLasVariablesDeLaBaseElArranqueFalla() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(Aplicacion.class)
                .run(argumentos("--POSTGRES_BASE=")))
                .hasRootCauseInstanceOf(VariablesFaltantesException.class)
                .rootCause()
                .hasMessageContaining("POSTGRES_BASE");
    }

    /** argumentos arma la configuración de la prueba; los extras reemplazan a los anteriores del mismo nombre */
    private static String[] argumentos(String... extras) {
        List<String> argumentos = new ArrayList<>(List.of(
                "--spring.grpc.server.address=127.0.0.1",
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--spring.grpc.server.health.schedule.delay=0",
                "--spring.grpc.server.health.schedule.period=1",
                "--POSTGRES_HOST=127.0.0.1",
                "--POSTGRES_PUERTO=1",
                "--POSTGRES_USUARIO=valor",
                "--POSTGRES_CONTRASENA=valor",
                "--POSTGRES_BASE=valor"));
        for (String extra : extras) {
            String nombre = extra.substring(0, extra.indexOf('=') + 1);
            argumentos.removeIf(argumento -> argumento.startsWith(nombre));
            argumentos.add(extra);
        }
        return argumentos.toArray(String[]::new);
    }

    /** esperarEstado consulta un servicio de salud hasta que responde el estado esperado o pasan quince segundos */
    private static ServingStatus esperarEstado(String servicio, ServingStatus esperado) {
        HealthCheckRequest peticion = HealthCheckRequest.newBuilder().setService(servicio).build();
        long limite = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        ServingStatus actual = ServingStatus.UNKNOWN;
        while (actual != esperado && System.nanoTime() < limite) {
            try {
                actual = HealthGrpc.newBlockingStub(canal).check(peticion).getStatus();
                Thread.sleep(100);
            } catch (StatusRuntimeException todaviaSinPublicar) {
                assertThat(todaviaSinPublicar.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND);
            } catch (InterruptedException interrumpida) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrumpida);
            }
        }
        return actual;
    }
}
