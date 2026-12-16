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
import ticketera.v1.InventarioServiceGrpc;

/** ArranqueDelContextoTest arranca el servicio sin base de datos y consulta la salud por el puerto público */
class ArranqueDelContextoTest {

    /** contexto es la aplicación completa, apuntada a un puerto donde no hay ninguna base */
    private static ConfigurableApplicationContext contexto;

    /** canal es el cliente del puerto público */
    private static ManagedChannel canal;

    /** arrancar levanta la aplicación en un puerto libre y abre el canal hacia él */
    @BeforeAll
    static void arrancar() {
        contexto = new SpringApplicationBuilder(Aplicacion.class, ServicioDePrueba.class).run(argumentos());
        int puerto = contexto.getBean(GrpcServerLifecycle.class).getPort();
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
    }

    /** detener cierra el canal y la aplicación */
    @AfterAll
    static void detener() {
        canal.shutdownNow();
        contexto.close();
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

    /** sinLasVariablesDeLaBaseElArranqueFalla verifica que el fallo nombra la variable ausente */
    @Test
    void sinLasVariablesDeLaBaseElArranqueFalla() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(Aplicacion.class)
                .run(argumentos("--POSTGRES_BASE=")))
                .hasRootCauseInstanceOf(VariablesFaltantesException.class)
                .rootCause()
                .hasMessageContaining("POSTGRES_BASE");
    }

    /** ServicioDePrueba es un servicio sin métodos implementados, necesario para que el servidor gRPC arranque */
    static class ServicioDePrueba extends InventarioServiceGrpc.InventarioServiceImplBase {
    }

    /** argumentos arma la configuración de la prueba; los extras reemplazan a los anteriores del mismo nombre */
    private static String[] argumentos(String... extras) {
        List<String> argumentos = new ArrayList<>(List.of(
                "--spring.grpc.server.address=127.0.0.1",
                "--spring.grpc.server.port=0",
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
