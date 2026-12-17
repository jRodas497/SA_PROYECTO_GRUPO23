package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventarioConResiliencia;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventarioRemoto;
import ticketera.ordenes.adaptador.pagos.CobrosEnPagos;
import ticketera.ordenes.adaptador.pagos.CobrosEnPagosConResiliencia;
import ticketera.ordenes.adaptador.pagos.CobrosEnPagosRemoto;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.pagos.adaptador.programacion.TareaDePagosTardios;
import ticketera.pagos.aplicacion.AprobarPagosTardios;
import ticketera.pagos.aplicacion.CobrarOrden;
import ticketera.pagos.aplicacion.RevertirPago;
import ticketera.pagos.aplicacion.puertos.PublicadorEventos;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.grpc.CanalDeCliente;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;
import ticketera.v1.CobrarOrdenRequest;
import ticketera.v1.CobrarOrdenResponse;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.PagosServiceGrpc;
import ticketera.v1.ResultadoConfirmacion;

/** ContextoPorDestinoPagosTest arranca el monolito completo con cada destino de Pagos y PostgreSQL real */
@Testcontainers(disabledWithoutDocker = true)
class ContextoPorDestinoPagosTest {

    /** POSTGRES es la base real de la prueba, con una base lógica por arranque */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** BEANS_DE_PAGOS son los que solo existen cuando Pagos se atiende en el monolito */
    private static final List<Class<?>> BEANS_DE_PAGOS = List.of(RepositorioPagos.class, PublicadorEventos.class,
            Transacciones.class, CobrarOrden.class, AprobarPagosTardios.class, RevertirPago.class,
            TareaDePagosTardios.class);

    /** TAREAS_DE_LA_SAGA son las tareas de Órdenes, que corren con cualquier destino */
    private static final List<String> TAREAS_DE_LA_SAGA =
            List.of("TareasDeLaSaga.pedirCobros", "TareasDeLaSaga.retomarDetenidas");

    /** CONFIRMACIONES guarda cada ConfirmarReserva que recibe el Inventario de prueba */
    private static final BlockingQueue<ConfirmarReservaRequest> CONFIRMACIONES = new LinkedBlockingQueue<>();

    /** COBROS guarda cada CobrarOrden que recibe el Pagos de prueba */
    private static final BlockingQueue<CobrarOrdenRequest> COBROS = new LinkedBlockingQueue<>();

    private static Server inventario;
    private static Server pagos;

    /** arrancar levanta un Inventario que confirma todo y un Pagos que cobra todo, cada uno anota lo que recibe */
    @BeforeAll
    static void arrancar() throws IOException {
        inventario = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new InventarioInternoServiceGrpc.InventarioInternoServiceImplBase() {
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
                })
                .build()
                .start();
        pagos = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new PagosServiceGrpc.PagosServiceImplBase() {
                    /** cobrarOrden anota la petición y responde que el cobro quedó pedido */
                    @Override
                    public void cobrarOrden(CobrarOrdenRequest peticion,
                            StreamObserver<CobrarOrdenResponse> respuesta) {
                        COBROS.add(peticion);
                        respuesta.onNext(CobrarOrdenResponse.getDefaultInstance());
                        respuesta.onCompleted();
                    }
                })
                .build()
                .start();
    }

    /** detener cierra los servicios de prueba */
    @AfterAll
    static void detener() {
        inventario.shutdownNow();
        pagos.shutdownNow();
    }

    /** enProcesoNadaCambia verifica los beans, el esquema, las tareas y el relay de siempre */
    @Test
    void enProcesoNadaCambia() throws Exception {
        String base = nuevaBase("pagos_en_proceso");
        try (ConfigurableApplicationContext contexto = monolito(base)) {
            for (Class<?> tipo : BEANS_DE_PAGOS) {
                assertEquals(1, contexto.getBeanNamesForType(tipo).length, tipo.getName());
            }
            assertInstanceOf(CobrosEnPagos.class, contexto.getBean(CobrosDePagos.class));
            assertEquals(0, contexto.getBeanNamesForType(CanalDeCliente.class).length);
            assertEquals(0, contexto.getBeanNamesForType(ProteccionDeLlamadas.class).length);
            assertTrue(tareas(contexto).containsAll(TAREAS_DE_LA_SAGA), () -> tareas(contexto).toString());
            assertTrue(tareas(contexto).contains("TareaDePagosTardios.ejecutar"), () -> tareas(contexto).toString());

            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            assertNotEquals(0, tablas(jdbc, "pagos"));
            UUID dePagos = fila(jdbc, "pagos", "PagoAprobado", "pago-aprobado");
            UUID deOrdenes = fila(jdbc, "ordenes", "OrdenCreada", "orden-creada");
            esperar(() -> intentada(jdbc, "ordenes", deOrdenes));

            assertTrue(intentada(jdbc, "pagos", dePagos));
        }
    }

    /** conGrpcNoHayPagosEnElMonolito verifica beans, tareas, relay y canal sobre una base con tablas de Pagos */
    @Test
    void conGrpcNoHayPagosEnElMonolito() throws Exception {
        String base = nuevaBase("pagos_por_grpc");
        new MigracionesPorModulo(List.of("pagos")).migrar(
                new DriverManagerDataSource(url(base), POSTGRES.getUsername(), POSTGRES.getPassword()));
        List<CanalDeCliente> canales;
        try (ConfigurableApplicationContext contexto = monolito(base, "--ticketera.pagos.destino=grpc")) {
            for (Class<?> tipo : BEANS_DE_PAGOS) {
                assertArrayEquals(new String[0], contexto.getBeanNamesForType(tipo), tipo.getName());
            }
            assertDecoradoYEnvolviendoAlCliente(contexto);
            assertEquals(Set.of("proteccionDePagos"), Set.of(contexto.getBeanNamesForType(ProteccionDeLlamadas.class)));
            assertTrue(tareas(contexto).containsAll(TAREAS_DE_LA_SAGA), () -> tareas(contexto).toString());
            assertTrue(tareas(contexto).contains("TareaDeExpiracion.ejecutar"), () -> tareas(contexto).toString());
            assertTrue(tareas(contexto).stream().noneMatch(tarea -> tarea.startsWith("TareaDePagosTardios")),
                    () -> tareas(contexto).toString());

            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID dePagos = fila(jdbc, "pagos", "PagoAprobado", "pago-aprobado");
            UUID deOrdenes = fila(jdbc, "ordenes", "OrdenCreada", "orden-creada");
            esperar(() -> intentada(jdbc, "ordenes", deOrdenes));
            Thread.sleep(Duration.ofSeconds(1));

            assertEquals(false, intentada(jdbc, "pagos", dePagos));
            canales = new ArrayList<>(contexto.getBeansOfType(CanalDeCliente.class).values());
            assertEquals(1, canales.size());
        }
        assertTrue(canales.get(0).cerrado());
    }

    /** assertDecoradoYEnvolviendoAlCliente comprueba que el puerto es el decorador y que envuelve al cliente remoto */
    private static void assertDecoradoYEnvolviendoAlCliente(ConfigurableApplicationContext contexto) {
        CobrosEnPagosConResiliencia decorador =
                assertInstanceOf(CobrosEnPagosConResiliencia.class, contexto.getBean(CobrosDePagos.class));
        assertInstanceOf(CobrosEnPagosRemoto.class, decorador.envuelto());
        assertSame(contexto.getBean("proteccionDePagos"), decorador.proteccion());
    }

    /** conGrpcNoSeMigraElEsquemaDePagos verifica que el esquema siga vacío con el destino grpc */
    @Test
    void conGrpcNoSeMigraElEsquemaDePagos() throws Exception {
        String base = nuevaBase("pagos_sin_migrar");
        try (ConfigurableApplicationContext contexto = monolito(base, "--ticketera.pagos.destino=grpc")) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);

            assertEquals(0, tablas(jdbc, "pagos"));
            assertNotEquals(0, tablas(jdbc, "ordenes"));
            assertNotEquals(0, tablas(jdbc, "inventario"));
        }
    }

    /** conLosDosPorGrpcCadaClienteUsaSuCanal verifica que cada llamada llegue solo al servicio que le corresponde */
    @Test
    void conLosDosPorGrpcCadaClienteUsaSuCanal() throws Exception {
        String base = nuevaBase("dos_por_grpc");
        CONFIRMACIONES.clear();
        COBROS.clear();
        UUID aConfirmar = UUID.randomUUID();
        UUID reserva = UUID.randomUUID();
        UUID aCobrar = UUID.randomUUID();
        try (ConfigurableApplicationContext contexto = monolito(base,
                "--ticketera.inventario.destino=grpc",
                "--ticketera.inventario.grpc.direccion=dns:///127.0.0.1:" + inventario.getPort(),
                "--ticketera.pagos.destino=grpc",
                "--ticketera.pagos.grpc.direccion=dns:///127.0.0.1:" + pagos.getPort(),
                "--ticketera.ordenes.saga.intervalo-cobros=PT0.2S",
                "--ticketera.ordenes.saga.intervalo-recuperacion=PT0.2S",
                "--ticketera.ordenes.saga.detenida-tras=PT0S")) {
            assertEquals(Set.of("canalDeInventario", "canalDePagos"),
                    Set.of(contexto.getBeanNamesForType(CanalDeCliente.class)));
            assertNotSame(contexto.getBean("canalDeInventario"), contexto.getBean("canalDePagos"));
            assertDecoradoYEnvolviendoAlCliente(contexto);
            assertEquals(Set.of("proteccionDePagos", "proteccionDeInventario"),
                    Set.of(contexto.getBeanNamesForType(ProteccionDeLlamadas.class)));
            ReservasEnInventarioConResiliencia reservas = assertInstanceOf(ReservasEnInventarioConResiliencia.class,
                    contexto.getBean(ReservasDeInventario.class));
            assertInstanceOf(ReservasEnInventarioRemoto.class, reservas.envuelto());
            assertSame(contexto.getBean("proteccionDeInventario"), reservas.proteccion());
            assertNotSame(contexto.getBean("proteccionDePagos"), reservas.proteccion());

            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            insertarOrden(jdbc, aConfirmar, reserva, "CONFIRMANDO_ASIENTO");
            insertarOrden(jdbc, aCobrar, UUID.randomUUID(), "PENDIENTE_PAGO");

            ConfirmarReservaRequest confirmada = CONFIRMACIONES.poll(20, TimeUnit.SECONDS);
            CobrarOrdenRequest cobrada = COBROS.poll(20, TimeUnit.SECONDS);

            assertNotNull(confirmada);
            assertEquals(aConfirmar.toString(), confirmada.getOrdenId());
            assertNotNull(cobrada);
            assertEquals(aCobrar.toString(), cobrada.getOrdenId());
            Thread.sleep(Duration.ofSeconds(1));
            assertTrue(CONFIRMACIONES.stream().noneMatch(c -> c.getOrdenId().equals(aCobrar.toString())));
            assertTrue(COBROS.stream().noneMatch(c -> c.getOrdenId().equals(aConfirmar.toString())));
        }
    }

    /** insertarOrden guarda una orden con la reserva vigente en el estado recibido */
    private static void insertarOrden(JdbcClient jdbc, UUID orden, UUID reserva, String estado) {
        jdbc.sql("INSERT INTO ordenes.ordenes (orden_id, reserva_id, comprador_id, clave_idempotencia,"
                        + " evento_id, asiento_id, moneda, total_centavos, estado, reserva_expira_en, creada_en,"
                        + " actualizada_en, correlation_id) VALUES (?, ?, 'comprador-1', ?, 'evento-1',"
                        + " 'asiento-1', 'GTQ', 80000, ?, now() + interval '5 minutes',"
                        + " now() - interval '1 minute', now() - interval '1 minute', 'compra-por-red-1')")
                .params(orden, reserva, "clave-" + orden, estado)
                .update();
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

    /** tablas devuelve cuántas tablas tiene un esquema */
    private static int tablas(JdbcClient jdbc, String esquema) {
        return jdbc.sql("SELECT count(*) FROM information_schema.tables WHERE table_schema = ?")
                .param(esquema).query(Integer.class).single();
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
