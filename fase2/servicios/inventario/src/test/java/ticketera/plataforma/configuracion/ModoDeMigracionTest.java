package ticketera.plataforma.configuracion;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.GrpcServerFactory;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.programacion.TareaDeExpiracion;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.outbox.PublicadorDeOutbox;

/** ModoDeMigracionTest comprueba que migrar solo corre Flyway sobre PostgreSQL real y termina con el código que corresponde */
@Testcontainers(disabledWithoutDocker = true)
class ModoDeMigracionTest {

    /** POSTGRES es la base real; cada prueba crea en ella una base lógica propia */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** elProcesoMigraYTerminaSinAbrirPuertos ejecuta la clase principal como el Job, con los dos puertos ocupados */
    @Test
    void elProcesoMigraYTerminaSinAbrirPuertos() throws Exception {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "como_job", true);
        try (ServerSocket publico = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ServerSocket interno = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ProcessBuilder proceso = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"),
                    Aplicacion.class.getName(), ModoDeMigracion.ARGUMENTO)
                    .redirectErrorStream(true);
            proceso.environment().putAll(base.variables());
            proceso.environment().putAll(Map.of(
                    "SPRING_GRPC_SERVER_PORT", String.valueOf(publico.getLocalPort()),
                    "TICKETERA_INVENTARIO_INTERNO_PUERTO", String.valueOf(interno.getLocalPort())));

            Process migracion = proceso.start();
            String salida = new String(migracion.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(migracion.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(migracion.exitValue()).as(salida).isZero();
            assertThat(salida).contains("Migración terminada").doesNotContain("publicador-outbox", "scheduling-");
        }
        assertThat(base.tablas()).containsExactlyInAnyOrder(
                "asientos_evento", "flyway_schema_history", "outbox", "outbox_trazas", "reservas");
    }

    /** migrarOtraVezTerminaBienSinCambios verifica que el Job se puede repetir en cada despliegue */
    @Test
    void migrarOtraVezTerminaBienSinCambios() throws SQLException {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "repetida", true);

        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();

        assertThat(base.consultar("SELECT count(*) FROM inventario.flyway_schema_history")).containsExactly("2");
    }

    /** sinElEsquemaCreadoFalla verifica que la migración no crea el esquema, que es tarea de la plataforma */
    @Test
    void sinElEsquemaCreadoFalla() throws SQLException {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "sin_esquema", false);

        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isEqualTo(1);
        assertThat(base.tablas()).isEmpty();
    }

    /** elContextoNoTieneServidoresNiTareas verifica que el modo no levanta gRPC, publicador ni expiración */
    @Test
    void elContextoNoTieneServidoresNiTareas() throws SQLException {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "contexto", true);

        try (ConfigurableApplicationContext contexto = ModoDeMigracion.contexto(base.argumentos())) {
            for (Class<?> tipo : List.of(GrpcServerFactory.class, GrpcServerLifecycle.class, ServidorInterno.class,
                    PublicadorDeOutbox.class, TareaDeExpiracion.class)) {
                assertThat(contexto.getBeanNamesForType(tipo)).as(tipo.getSimpleName()).isEmpty();
            }
            assertThat(base.tablas()).isEmpty();
        }
    }
}
