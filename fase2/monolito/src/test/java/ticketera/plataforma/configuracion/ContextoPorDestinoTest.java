package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.grpc.ServicioDeInventario;
import ticketera.inventario.adaptador.programacion.TareaDeExpiracion;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.ExpirarReservas;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventario;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventarioConResiliencia;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventarioRemoto;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.grpc.CanalDeCliente;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ResultadoConfirmacion;

/** ContextoPorDestinoTest arranca el monolito completo con cada destino de Inventario y PostgreSQL real */
@Testcontainers(disabledWithoutDocker = true)
class ContextoPorDestinoTest {

    /** POSTGRES es la base real de la prueba, con una base lógica por arranque */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** BEANS_DE_INVENTARIO son los que solo existen cuando Inventario se atiende en el monolito */
    private static final List<Class<?>> BEANS_DE_INVENTARIO = List.of(RepositorioAsientos.class,
            RepositorioReservas.class, PublicadorEventos.class, Transacciones.class, ReservarAsiento.class,
            ConsultarDisponibilidad.class, ExpirarReservas.class, GestionReservas.class, InicializarAsientos.class,
            SemillaDeInventario.class, ServicioDeInventario.class, TareaDeExpiracion.class);

    /** CONFIRMACIONES guarda cada ConfirmarReserva que recibe el Inventario de prueba */
    private static final BlockingQueue<ConfirmarReservaRequest> CONFIRMACIONES = new LinkedBlockingQueue<>();

    /** CORRELACIONES guarda el x-correlation-id de cada llamada que recibe el Inventario de prueba */
    private static final BlockingQueue<String> CORRELACIONES = new LinkedBlockingQueue<>();

    private static Server inventario;

    /** arrancar levanta un puerto interno de Inventario que confirma todo y anota lo que recibe */
    @BeforeAll
    static void arrancar() throws IOException {
        inventario = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(ServerInterceptors.intercept(new InventarioInternoServiceGrpc.InventarioInternoServiceImplBase() {
                    /** confirmarReserva anota la petición y responde que el asiento quedó vendido */
                    @Override
                    public void confirmarReserva(ConfirmarReservaRequest peticion,
                            StreamObserver<ConfirmarReservaResponse> respuesta) {
                        CONFIRMACIONES.add(peticion);
                        respuesta.onNext(ConfirmarReservaResponse.newBuilder()
                                .setResultado(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA)
                                .build());
                        respuesta.onCompleted();
                    }
                }, new ServerInterceptor() {
                    /** interceptCall anota la correlación recibida */
                    @Override
                    public <S, R> ServerCall.Listener<S> interceptCall(
                            ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
                        CORRELACIONES.add(String.valueOf(cabeceras.get(
                                Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER))));
                        return siguiente.startCall(llamada, cabeceras);
                    }
                }))
                .build()
                .start();
    }

    /** detener cierra el Inventario de prueba */
    @AfterAll
    static void detener() {
        inventario.shutdownNow();
    }

    /** enProcesoNadaCambia verifica los beans, el puerto, el servicio público, las tareas y el relay de siempre */
    @Test
    void enProcesoNadaCambia() throws Exception {
        String base = nuevaBase("en_proceso");
        try (ConfigurableApplicationContext contexto = monolito(base)) {
            for (Class<?> tipo : BEANS_DE_INVENTARIO) {
                assertEquals(1, contexto.getBeanNamesForType(tipo).length, tipo.getName());
            }
            assertInstanceOf(ReservasEnInventario.class, contexto.getBean(ReservasDeInventario.class));
            assertEquals(0, contexto.getBeanNamesForType(ProteccionDeLlamadas.class).length);
            assertEquals(0, contexto.getBeanNamesForType(CanalDeCliente.class).length);
            assertEquals(Status.Code.UNAUTHENTICATED, disponibilidadSinToken(contexto));
            assertTrue(tareas(contexto).containsAll(List.of("TareasDeLaSaga.pedirCobros",
                    "TareasDeLaSaga.retomarDetenidas", "TareaDePagosTardios.ejecutar", "TareaDeExpiracion.ejecutar")),
                    () -> tareas(contexto).toString());

            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            assertNotEquals(0, contar(jdbc, "inventario.asientos_evento"));
            UUID deInventario = fila(jdbc, "inventario", "ReservaCreada", "reserva-creada");
            UUID deOrdenes = fila(jdbc, "ordenes", "OrdenCreada", "orden-creada");
            esperar(() -> intentada(jdbc, "ordenes", deOrdenes));

            assertTrue(intentada(jdbc, "inventario", deInventario));
        }
    }

    /** conGrpcNoHayInventarioEnElMonolito verifica beans ausentes, servicio público apagado, tareas y canal sobre una base que ya tiene las tablas de Inventario */
    @Test
    void conGrpcNoHayInventarioEnElMonolito() throws Exception {
        String base = nuevaBase("por_grpc");
        new MigracionesPorModulo(List.of("inventario")).migrar(
                new DriverManagerDataSource(url(base), POSTGRES.getUsername(), POSTGRES.getPassword()));
        CanalDeCliente canal;
        try (ConfigurableApplicationContext contexto = monolito(base, "--ticketera.inventario.destino=grpc")) {
            for (Class<?> tipo : BEANS_DE_INVENTARIO) {
                assertArrayEquals(new String[0], contexto.getBeanNamesForType(tipo), tipo.getName());
            }
            ReservasEnInventarioConResiliencia reservas = assertInstanceOf(ReservasEnInventarioConResiliencia.class,
                    contexto.getBean(ReservasDeInventario.class));
            assertInstanceOf(ReservasEnInventarioRemoto.class, reservas.envuelto());
            assertSame(contexto.getBean("proteccionDeInventario"), reservas.proteccion());
            assertEquals(List.of("proteccionDeInventario"),
                    List.of(contexto.getBeanNamesForType(ProteccionDeLlamadas.class)));
            assertEquals(Status.Code.UNIMPLEMENTED, disponibilidadSinToken(contexto));
            assertTrue(tareas(contexto).containsAll(List.of("TareasDeLaSaga.pedirCobros",
                    "TareasDeLaSaga.retomarDetenidas", "TareaDePagosTardios.ejecutar")),
                    () -> tareas(contexto).toString());
            assertTrue(tareas(contexto).stream().noneMatch(tarea -> tarea.startsWith("TareaDeExpiracion")));

            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            assertEquals(0, contar(jdbc, "inventario.asientos_evento"));
            UUID deInventario = fila(jdbc, "inventario", "ReservaCreada", "reserva-creada");
            UUID deOrdenes = fila(jdbc, "ordenes", "OrdenCreada", "orden-creada");
            esperar(() -> intentada(jdbc, "ordenes", deOrdenes));
            Thread.sleep(Duration.ofSeconds(1));

            assertEquals(false, intentada(jdbc, "inventario", deInventario));
            canal = contexto.getBean(CanalDeCliente.class);
        }
        assertTrue(canal.cerrado());
    }

    /** conGrpcLaTareaDeRecuperacionConfirmaPorLaRed verifica el camino completo hasta el puerto interno */
    @Test
    void conGrpcLaTareaDeRecuperacionConfirmaPorLaRed() throws Exception {
        String base = nuevaBase("saga_por_grpc");
        CONFIRMACIONES.clear();
        CORRELACIONES.clear();
        UUID orden = UUID.randomUUID();
        UUID reserva = UUID.randomUUID();
        try (ConfigurableApplicationContext contexto = monolito(base,
                "--ticketera.inventario.destino=grpc",
                "--ticketera.inventario.grpc.direccion=dns:///127.0.0.1:" + inventario.getPort(),
                "--ticketera.ordenes.saga.intervalo-recuperacion=PT0.2S",
                "--ticketera.ordenes.saga.detenida-tras=PT0S")) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO ordenes.ordenes (orden_id, reserva_id, comprador_id, clave_idempotencia,"
                            + " evento_id, asiento_id, moneda, total_centavos, estado, reserva_expira_en, creada_en,"
                            + " actualizada_en, correlation_id) VALUES (?, ?, 'comprador-1', 'clave-1', 'evento-1',"
                            + " 'asiento-1', 'GTQ', 80000, 'CONFIRMANDO_ASIENTO', now() + interval '5 minutes',"
                            + " now() - interval '1 minute', now() - interval '1 minute', 'compra-por-red-1')")
                    .params(orden, reserva)
                    .update();

            ConfirmarReservaRequest recibida = CONFIRMACIONES.poll(20, TimeUnit.SECONDS);

            assertEquals(ConfirmarReservaRequest.newBuilder()
                    .setReservaId(reserva.toString())
                    .setOrdenId(orden.toString())
                    .build(), recibida);
            assertEquals("compra-por-red-1", CORRELACIONES.poll(1, TimeUnit.SECONDS));
            esperar(() -> !"CONFIRMANDO_ASIENTO".equals(estado(jdbc, orden)));
            assertTrue(List.of("PENDIENTE_BOLETO", "COMPLETADA").contains(estado(jdbc, orden)), estado(jdbc, orden));
        }
    }

    /** nuevaBase crea una base lógica con los esquemas de los módulos */
    private static String nuevaBase(String nombre) throws SQLException {
        try (Connection conexion = conexion(POSTGRES.getDatabaseName());
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE DATABASE " + nombre);
        }
        try (Connection conexion = conexion(nombre); Statement sentencia = conexion.createStatement()) {
            for (String modulo : ModulosDePersistencia.NOMBRES) {
                sentencia.execute("CREATE SCHEMA " + modulo);
            }
        }
        return nombre;
    }

    /** conexion abre una conexión directa a una base del contenedor */
    private static Connection conexion(String base) throws SQLException {
        return DriverManager.getConnection(url(base), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** url arma la dirección JDBC de una base del contenedor */
    private static String url(String base) {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + base;
    }

    /** monolito arranca la aplicación real con puertos libres y con Kafka, el registro y Redis cerrados */
    private static ConfigurableApplicationContext monolito(String base, String... extra) {
        List<String> argumentos = new ArrayList<>(List.of(
                "--POSTGRES_HOST=" + POSTGRES.getHost(),
                "--POSTGRES_PUERTO=" + POSTGRES.getMappedPort(5432),
                "--POSTGRES_BASE=" + base,
                "--POSTGRES_USUARIO=" + POSTGRES.getUsername(),
                "--POSTGRES_CONTRASENA=" + POSTGRES.getPassword(),
                "--spring.grpc.server.port=0",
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

    /** disponibilidadSinToken llama al método público de Inventario y devuelve el código con que responde */
    private static Status.Code disponibilidadSinToken(ConfigurableApplicationContext contexto) {
        ManagedChannel canal = Grpc.newChannelBuilder(
                "127.0.0.1:" + contexto.getBean(GrpcServerLifecycle.class).getPort(),
                InsecureChannelCredentials.create()).build();
        try {
            return assertThrows(StatusRuntimeException.class, () -> InventarioServiceGrpc.newBlockingStub(canal)
                    .withDeadlineAfter(10, TimeUnit.SECONDS)
                    .obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance()))
                    .getStatus().getCode();
        } finally {
            canal.shutdownNow();
        }
    }

    /** tareas devuelve las tareas programadas como Clase.método */
    private static List<String> tareas(ConfigurableApplicationContext contexto) {
        return contexto.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                .flatMap(registro -> registro.getScheduledTasks().stream())
                .map(tarea -> tarea.getTask().toString())
                .map(nombre -> nombre.replaceAll("^.*\\.([A-Za-z]+\\.[A-Za-z]+)$", "$1"))
                .toList();
    }

    /** fila inserta en la outbox del módulo un evento sin contenido, que el relay marca con error si la lee */
    private static UUID fila(JdbcClient jdbc, String modulo, String tipo, String topico) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO " + modulo + ".outbox (id, tipo_evento, topico, clave, payload)"
                        + " VALUES (?, ?, ?, 'clave', CAST('{}' AS jsonb))")
                .params(id, tipo, topico)
                .update();
        return id;
    }

    /** intentada indica si el relay ya trató de publicar la fila */
    private static boolean intentada(JdbcClient jdbc, String modulo, UUID id) {
        return jdbc.sql("SELECT ultimo_error IS NOT NULL FROM " + modulo + ".outbox WHERE id = ?")
                .param(id)
                .query(Boolean.class)
                .single();
    }

    /** contar devuelve las filas de una tabla */
    private static int contar(JdbcClient jdbc, String tabla) {
        return jdbc.sql("SELECT count(*) FROM " + tabla).query(Integer.class).single();
    }

    /** estado devuelve el estado guardado de una orden */
    private static String estado(JdbcClient jdbc, UUID orden) {
        return jdbc.sql("SELECT estado FROM ordenes.ordenes WHERE orden_id = ?").param(orden)
                .query(String.class).single();
    }

    /** esperar repite la condición hasta que se cumple o pasan veinte segundos */
    private static void esperar(BooleanSupplier condicion) throws InterruptedException {
        long limite = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condicion.getAsBoolean()) {
            assertTrue(System.nanoTime() < limite, "la condición no se cumplió en 20 s");
            Thread.sleep(100);
        }
    }
}
