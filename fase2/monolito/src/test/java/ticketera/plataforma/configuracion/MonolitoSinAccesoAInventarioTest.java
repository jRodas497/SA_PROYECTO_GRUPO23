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
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.ExecConfig;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.plataforma.Aplicacion;

/** MonolitoSinAccesoAInventarioTest arranca el monolito sobre una base creada y cortada con los scripts de infra/datos/postgres */
@Testcontainers(disabledWithoutDocker = true)
class MonolitoSinAccesoAInventarioTest {

    /** POSTGRES es la base real, donde corren los scripts y a la que se conecta el monolito */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** SCRIPTS es la carpeta de los scripts de la base, vista desde el módulo del monolito */
    private static final Path SCRIPTS = Path.of("..", "infra", "datos", "postgres");

    /** CONTRASENAS son las de los roles que crea el script, distintas en cada ejecución de la prueba */
    private static final Map<String, String> CONTRASENAS = Map.of(
            "CONTRASENA_MONOLITO", UUID.randomUUID().toString(),
            "CONTRASENA_INVENTARIO", UUID.randomUUID().toString(),
            "CONTRASENA_PAGOS", UUID.randomUUID().toString(),
            "CONTRASENA_KEYCLOAK", UUID.randomUUID().toString());

    /** copiarScripts deja en el contenedor una copia de los dos scripts */
    @BeforeAll
    static void copiarScripts() {
        POSTGRES.copyFileToContainer(
                MountableFile.forHostPath(SCRIPTS.resolve("crear-bases.sh")), "/tmp/crear-bases.sh");
        POSTGRES.copyFileToContainer(MountableFile.forHostPath(SCRIPTS.resolve("corte/corte.sh")), "/tmp/corte.sh");
    }

    /** prepararBase borra la base del monolito y vuelve a crear bases, roles y esquemas */
    @BeforeEach
    void prepararBase() throws Exception {
        try (Connection conexion = administrador(POSTGRES.getDatabaseName());
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute("DROP DATABASE IF EXISTS ticketera WITH (FORCE)");
        }
        Map<String, String> variables = new HashMap<>(CONTRASENAS);
        variables.put("PGUSER", POSTGRES.getUsername());
        ejecutar(variables, "sh", "/tmp/crear-bases.sh");
    }

    /** enProcesoSinPrivilegiosNoArranca es el control: comprueba que la revocación impide de verdad usar el esquema */
    @Test
    void enProcesoSinPrivilegiosNoArranca() throws Exception {
        monolito("en-proceso").close();
        corte("revocar");

        RuntimeException falla = assertThrows(RuntimeException.class, () -> monolito("en-proceso").close());

        String causas = causas(falla);
        assertTrue(causas.contains("permission denied for schema inventario"), causas);
    }

    /** conGrpcArrancaSinPrivilegiosSobreElEsquema verifica el arranque después del corte de permisos */
    @Test
    void conGrpcArrancaSinPrivilegiosSobreElEsquema() throws Exception {
        monolito("en-proceso").close();
        List<String> historial = historialDeInventario();
        corte("revocar");

        try (ConfigurableApplicationContext contexto = monolito("grpc")) {
            exigirListo(contexto);
        }

        assertEquals("f", valor("SELECT has_schema_privilege('monolito', 'inventario', 'USAGE')"));
        assertEquals(historial, historialDeInventario());
    }

    /** conGrpcArrancaSinElEsquema verifica que el monolito no necesita que el esquema exista ni lo crea */
    @Test
    void conGrpcArrancaSinElEsquema() throws Exception {
        sentencia("DROP SCHEMA inventario CASCADE");

        try (ConfigurableApplicationContext contexto = monolito("grpc")) {
            exigirListo(contexto);
        }

        assertEquals("0", valor("SELECT count(*) FROM pg_namespace WHERE nspname = 'inventario'"));
    }

    /** volverAEnProcesoDespuesDeRestaurarFunciona verifica que tras devolver los permisos se vuelve a reservar */
    @Test
    void volverAEnProcesoDespuesDeRestaurarFunciona() throws Exception {
        monolito("en-proceso").close();
        List<String> historial = historialDeInventario();
        corte("revocar");
        monolito("grpc").close();
        corte("restaurar");

        try (ConfigurableApplicationContext contexto = monolito("en-proceso")) {
            exigirListo(contexto);
            String evento = valor("SELECT evento_id FROM inventario.asientos_evento"
                    + " WHERE estado = 'DISPONIBLE' ORDER BY evento_id, asiento_id LIMIT 1");
            String asiento = valor("SELECT asiento_id FROM inventario.asientos_evento"
                    + " WHERE estado = 'DISPONIBLE' ORDER BY evento_id, asiento_id LIMIT 1");

            assertEquals(EstadoReserva.ACTIVA, contexto.getBean(ReservarAsiento.class)
                    .ejecutar(new ReservarAsiento.Solicitud("comprador-1", evento, asiento, "solicitud-1"))
                    .estado());
        }

        assertEquals(historial, historialDeInventario());
    }

    /** enUnEntornoNuevoVolverAEnProcesoCreaLasTablas verifica una base que arrancó primero con el destino grpc */
    @Test
    void enUnEntornoNuevoVolverAEnProcesoCreaLasTablas() throws Exception {
        monolito("grpc").close();
        assertEquals("0", valor("SELECT count(*) FROM pg_tables WHERE schemaname = 'inventario'"));

        monolito("en-proceso").close();

        assertFalse(historialDeInventario().isEmpty());
        assertTrue(Integer.parseInt(valor("SELECT count(*) FROM inventario.asientos_evento")) > 0);
    }

    /** monolito arranca la aplicación real con el rol monolito, puertos libres y Kafka, el registro y Redis cerrados */
    private static ConfigurableApplicationContext monolito(String destino) {
        return new SpringApplicationBuilder(Aplicacion.class)
                .initializers(SinClasesDePrueba::en)
                .run("--POSTGRES_HOST=" + POSTGRES.getHost(),
                        "--POSTGRES_PUERTO=" + POSTGRES.getMappedPort(5432),
                        "--POSTGRES_BASE=ticketera",
                        "--POSTGRES_USUARIO=monolito",
                        "--POSTGRES_CONTRASENA=" + CONTRASENAS.get("CONTRASENA_MONOLITO"),
                        "--ticketera.inventario.destino=" + destino,
                        "--spring.grpc.server.port=0",
                        "--spring.grpc.server.health.schedule.delay=0",
                        "--spring.grpc.server.health.schedule.period=1",
                        "--spring.data.redis.port=1",
                        "--ticketera.eventos.intervalo=200ms",
                        "--ticketera.eventos.tiempo-envio=1s",
                        "--ticketera.eventos.servidores=127.0.0.1:1",
                        "--ticketera.eventos.registro-url=http://127.0.0.1:1");
    }

    /** exigirListo consulta la salud readiness hasta que responde SERVING o pasan veinte segundos */
    private static void exigirListo(ConfigurableApplicationContext contexto) throws InterruptedException {
        ManagedChannel canal = Grpc.newChannelBuilderForAddress("127.0.0.1",
                contexto.getBean(GrpcServerLifecycle.class).getPort(), InsecureChannelCredentials.create()).build();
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
        assertEquals(ServingStatus.SERVING, estado);
    }

    /** corte aplica al esquema inventario la acción indicada del script de corte */
    private static void corte(String accion) throws IOException, InterruptedException {
        ejecutar(Map.of(), "sh", "/tmp/corte.sh", "inventario", accion);
    }

    /** ejecutar corre un comando en el contenedor y falla con su error, sin contraseñas, si no termina bien */
    private static void ejecutar(Map<String, String> variables, String... comando)
            throws IOException, InterruptedException {
        ExecResult resultado = POSTGRES.execInContainer(
                ExecConfig.builder().command(comando).envVars(variables).build());
        assertEquals(0, resultado.getExitCode(), () -> sinContrasenas(resultado.getStderr()));
    }

    /** sinContrasenas reemplaza en un texto las contraseñas de la prueba */
    private static String sinContrasenas(String texto) {
        for (String contrasena : CONTRASENAS.values()) {
            texto = texto.replace(contrasena, "***");
        }
        return texto;
    }

    /** causas une los mensajes de una falla y de todas sus causas */
    private static String causas(Throwable falla) {
        StringBuilder mensajes = new StringBuilder();
        for (Throwable causa = falla; causa != null; causa = causa.getCause()) {
            mensajes.append(causa.getMessage()).append('\n');
        }
        return sinContrasenas(mensajes.toString());
    }

    /** historialDeInventario devuelve las filas del historial de Flyway del esquema inventario */
    private static List<String> historialDeInventario() throws SQLException {
        try (Connection conexion = administrador("ticketera");
                Statement sentencia = conexion.createStatement();
                ResultSet filas = sentencia.executeQuery("SELECT installed_rank || ':' || checksum || ':'"
                        + " || installed_on FROM inventario.flyway_schema_history ORDER BY installed_rank")) {
            List<String> historial = new ArrayList<>();
            while (filas.next()) {
                historial.add(filas.getString(1));
            }
            return historial;
        }
    }

    /** valor devuelve como texto el primer dato de una consulta hecha como administrador */
    private static String valor(String consulta) throws SQLException {
        try (Connection conexion = administrador("ticketera");
                Statement sentencia = conexion.createStatement();
                ResultSet filas = sentencia.executeQuery(consulta)) {
            assertTrue(filas.next(), consulta);
            return filas.getString(1);
        }
    }

    /** sentencia corre como administrador una sentencia sin resultado */
    private static void sentencia(String sql) throws SQLException {
        try (Connection conexion = administrador("ticketera");
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute(sql);
        }
    }

    /** administrador abre una conexión con el usuario principal del contenedor a la base indicada */
    private static Connection administrador(String base) throws SQLException {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + base;
        return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
