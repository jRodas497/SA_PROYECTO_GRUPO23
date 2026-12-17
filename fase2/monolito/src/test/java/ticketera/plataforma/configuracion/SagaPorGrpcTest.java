package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.ordenes.adaptador.programacion.TareasDeLaSaga;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;
import ticketera.v1.CobrarOrdenRequest;
import ticketera.v1.CobrarOrdenResponse;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.ConsultarPagoRequest;
import ticketera.v1.ConsultarPagoResponse;
import ticketera.v1.EstadoPago;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.LiberarReservaResponse;
import ticketera.v1.Pago;
import ticketera.v1.PagosServiceGrpc;
import ticketera.v1.ResultadoConfirmacion;
import ticketera.v1.ResultadoLiberacion;
import ticketera.v1.ResultadoReversion;
import ticketera.v1.RevertirPagoRequest;
import ticketera.v1.RevertirPagoResponse;

/**
 * SagaPorGrpcTest recorre la Saga de compra con el monolito real, PostgreSQL real y Inventario y Pagos como dos
 * servidores de prueba por la red. Los eventos de pago y de reserva se entregan llamando al orquestador, sin Kafka, y
 * las tareas de la Saga se ejecutan a mano para que cada prueba controle cuándo corre la recuperación.
 */
@Testcontainers(disabledWithoutDocker = true)
class SagaPorGrpcTest {

    /** POSTGRES es la base real de la prueba, con una base lógica por prueba */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** LLAMADAS anota cada llamada que reciben los servidores de prueba como "Método id" */
    private static final List<String> LLAMADAS = new CopyOnWriteArrayList<>();

    private static final Guion<ConfirmarReservaResponse> CONFIRMACIONES = new Guion<>();
    private static final Guion<LiberarReservaResponse> LIBERACIONES = new Guion<>();
    private static final Guion<CobrarOrdenResponse> COBROS = new Guion<>();
    private static final Guion<ConsultarPagoResponse> CONSULTAS = new Guion<>();
    private static final Guion<RevertirPagoResponse> REVERSIONES = new Guion<>();

    private static Server inventario;
    private static Server pagos;

    /** Guion guarda, por cada id, las respuestas que debe dar el servidor de prueba antes de volver a la normal */
    private static final class Guion<R> {

        private final ConcurrentHashMap<String, Queue<Consumer<StreamObserver<R>>>> pasos = new ConcurrentHashMap<>();

        /** primero programa las respuestas de las próximas llamadas con ese id */
        @SafeVarargs
        final void primero(String id, Consumer<StreamObserver<R>>... respuestas) {
            pasos.computeIfAbsent(id, clave -> new ConcurrentLinkedQueue<>()).addAll(List.of(respuestas));
        }

        /** responder da la siguiente respuesta programada para el id o, si no queda ninguna, la normal */
        void responder(String id, StreamObserver<R> salida, Consumer<StreamObserver<R>> normal) {
            Queue<Consumer<StreamObserver<R>>> cola = pasos.get(id);
            Consumer<StreamObserver<R>> respuesta = cola == null ? null : cola.poll();
            (respuesta == null ? normal : respuesta).accept(salida);
        }
    }

    /** dar responde con el mensaje recibido */
    private static <R> Consumer<StreamObserver<R>> dar(R mensaje) {
        return salida -> {
            salida.onNext(mensaje);
            salida.onCompleted();
        };
    }

    /** caer responde con un error gRPC del código recibido */
    private static <R> Consumer<StreamObserver<R>> caer(io.grpc.Status.Code codigo) {
        return salida -> salida.onError(io.grpc.Status.fromCode(codigo).asRuntimeException());
    }

    /** callar no responde, así que el cliente termina por su plazo */
    private static <R> Consumer<StreamObserver<R>> callar() {
        return salida -> { };
    }

    /** arrancar levanta los dos servidores de prueba, que responden bien salvo lo que programe cada prueba */
    @BeforeAll
    static void arrancar() throws IOException {
        inventario = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new InventarioInternoServiceGrpc.InventarioInternoServiceImplBase() {
                    /** confirmarReserva anota la llamada y confirma la venta salvo que la prueba diga otra cosa */
                    @Override
                    public void confirmarReserva(ConfirmarReservaRequest peticion,
                            StreamObserver<ConfirmarReservaResponse> salida) {
                        LLAMADAS.add("ConfirmarReserva " + peticion.getReservaId());
                        CONFIRMACIONES.responder(peticion.getReservaId(), salida,
                                dar(ConfirmarReservaResponse.newBuilder()
                                        .setResultado(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA)
                                        .build()));
                    }

                    /** liberarReserva anota la llamada y libera el asiento salvo que la prueba diga otra cosa */
                    @Override
                    public void liberarReserva(LiberarReservaRequest peticion,
                            StreamObserver<LiberarReservaResponse> salida) {
                        LLAMADAS.add("LiberarReserva " + peticion.getReservaId());
                        LIBERACIONES.responder(peticion.getReservaId(), salida,
                                dar(LiberarReservaResponse.newBuilder()
                                        .setResultado(ResultadoLiberacion.RESULTADO_LIBERACION_LIBERADA)
                                        .build()));
                    }
                })
                .build()
                .start();
        pagos = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new PagosServiceGrpc.PagosServiceImplBase() {
                    /** cobrarOrden anota la llamada y acepta el cobro salvo que la prueba diga otra cosa */
                    @Override
                    public void cobrarOrden(CobrarOrdenRequest peticion, StreamObserver<CobrarOrdenResponse> salida) {
                        LLAMADAS.add("CobrarOrden " + peticion.getOrdenId());
                        COBROS.responder(peticion.getOrdenId(), salida, dar(CobrarOrdenResponse.newBuilder()
                                .setPago(pago(peticion.getOrdenId(), EstadoPago.ESTADO_PAGO_APROBADO))
                                .setCreado(true)
                                .build()));
                    }

                    /** consultarPago anota la llamada y, salvo que la prueba diga otra cosa, dice que no hay pago */
                    @Override
                    public void consultarPago(ConsultarPagoRequest peticion,
                            StreamObserver<ConsultarPagoResponse> salida) {
                        LLAMADAS.add("ConsultarPago " + peticion.getOrdenId());
                        CONSULTAS.responder(peticion.getOrdenId(), salida, sinPago());
                    }

                    /** revertirPago anota la llamada y revierte el pago salvo que la prueba diga otra cosa */
                    @Override
                    public void revertirPago(RevertirPagoRequest peticion,
                            StreamObserver<RevertirPagoResponse> salida) {
                        LLAMADAS.add("RevertirPago " + peticion.getOrdenId());
                        REVERSIONES.responder(peticion.getOrdenId(), salida, dar(RevertirPagoResponse.newBuilder()
                                .setResultado(ResultadoReversion.RESULTADO_REVERSION_REVERTIDO)
                                .build()));
                    }
                })
                .build()
                .start();
    }

    /** detener cierra los servidores de prueba */
    @AfterAll
    static void detener() {
        inventario.shutdownNow();
        pagos.shutdownNow();
    }

    /** elFlujoFeliz verifica el cobro pedido, el pago aprobado y la orden completada con el asiento vendido */
    @Test
    void elFlujoFeliz() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_feliz"))) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");

            tareas(contexto).pedirCobros();

            assertEquals(1, llamadas("CobrarOrden", orden));
            assertTrue(cobroSolicitado(jdbc, orden));
            assertEquals(Optional.of(EstadoOrden.COMPLETADA), saga(contexto).alAprobarPago(orden));
            assertEquals(1, llamadas("ConfirmarReserva", reservaDe(jdbc, orden)));
            assertEquals("PAGO_APROBADO,CONFIRMANDO_ASIENTO,PENDIENTE_BOLETO,COMPLETADA", pasos(jdbc, orden));
        }
    }

    /** inventarioSinRespuestaAlConfirmarSeReintentaEnLaMismaLlamada verifica que la orden termine sin la tarea */
    @Test
    void inventarioSinRespuestaAlConfirmarSeReintentaEnLaMismaLlamada() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_inventario_reintento"))) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            String reserva = reservaDe(jdbc, orden);
            CONFIRMACIONES.primero(reserva, caer(io.grpc.Status.Code.UNAVAILABLE));

            Optional<EstadoOrden> alAprobar = saga(contexto).alAprobarPago(orden);

            assertEquals(Optional.of(EstadoOrden.COMPLETADA), alAprobar);
            assertEquals("COMPLETADA", estado(jdbc, orden));
            assertEquals(2, llamadas("ConfirmarReserva", reserva));
            assertEquals("PAGO_APROBADO,CONFIRMANDO_ASIENTO,PENDIENTE_BOLETO,COMPLETADA", pasos(jdbc, orden));
        }
    }

    /** inventarioSinRespuestaAlConfirmarSeRecuperaDespues verifica que el evento se confirme y la tarea termine */
    @Test
    void inventarioSinRespuestaAlConfirmarSeRecuperaDespues() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_sin_inventario"),
                "--ticketera.resiliencia.inventario.intentos-maximos=1")) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            String reserva = reservaDe(jdbc, orden);
            CONFIRMACIONES.primero(reserva, caer(io.grpc.Status.Code.UNAVAILABLE));

            Optional<EstadoOrden> alAprobar = saga(contexto).alAprobarPago(orden);

            assertEquals(Optional.of(EstadoOrden.CONFIRMANDO_ASIENTO), alAprobar);
            assertEquals("CONFIRMANDO_ASIENTO", estado(jdbc, orden));
            tareas(contexto).retomarDetenidas();
            assertEquals("COMPLETADA", estado(jdbc, orden));
            assertEquals(2, llamadas("ConfirmarReserva", reserva));
            assertEquals("PAGO_APROBADO,CONFIRMANDO_ASIENTO,PENDIENTE_BOLETO,COMPLETADA", pasos(jdbc, orden));
        }
    }

    /** pagosSinRespuestaConPagoAprobadoNoRepiteElCobro verifica que la consulta evite cobrar dos veces */
    @Test
    void pagosSinRespuestaConPagoAprobadoNoRepiteElCobro() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_pago_aprobado"))) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            COBROS.primero(orden.toString(), callar());
            CONSULTAS.primero(orden.toString(), dar(ConsultarPagoResponse.newBuilder()
                    .setPago(pago(orden.toString(), EstadoPago.ESTADO_PAGO_APROBADO)).build()));

            tareas(contexto).pedirCobros();
            tareas(contexto).pedirCobros();

            assertEquals(1, llamadas("CobrarOrden", orden));
            assertEquals(1, llamadas("ConsultarPago", orden));
            assertTrue(cobroSolicitado(jdbc, orden));
            assertEquals("PENDIENTE_PAGO", estado(jdbc, orden));
        }
    }

    /** pagosSinRespuestaSinPagoSeReintentaEnLaMismaPasada verifica que el reintento cobre sin esperar a la pasada */
    @Test
    void pagosSinRespuestaSinPagoSeReintentaEnLaMismaPasada() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_sin_pago_reintento"))) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            COBROS.primero(orden.toString(), callar());

            tareas(contexto).pedirCobros();

            assertEquals(2, llamadas("CobrarOrden", orden));
            assertEquals(1, llamadas("ConsultarPago", orden));
            assertTrue(cobroSolicitado(jdbc, orden));
            assertEquals("PENDIENTE_PAGO", estado(jdbc, orden));
        }
    }

    /** pagosSinRespuestaSinPagoRepiteElCobro verifica que sin reintentos la pasada siguiente cobre otra vez */
    @Test
    void pagosSinRespuestaSinPagoRepiteElCobro() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_sin_pago"),
                "--ticketera.resiliencia.pagos.intentos-maximos=1")) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            COBROS.primero(orden.toString(), callar());

            tareas(contexto).pedirCobros();

            assertEquals(1, llamadas("CobrarOrden", orden));
            assertEquals(1, llamadas("ConsultarPago", orden));
            assertFalse(cobroSolicitado(jdbc, orden));
            assertEquals("PENDIENTE_PAGO", estado(jdbc, orden));

            tareas(contexto).pedirCobros();

            assertEquals(2, llamadas("CobrarOrden", orden));
            assertTrue(cobroSolicitado(jdbc, orden));
            assertEquals("PENDIENTE_PAGO", estado(jdbc, orden));
        }
    }

    /**
     * conElCircuitoDePagosAbiertoLaOrdenQuedaPendienteYSeAtiendeAlCerrarse verifica que, abierto el circuito, la
     * pasada se corta sin llamar a Pagos y que la orden pendiente se cobra cuando el circuito vuelve a cerrar
     */
    @Test
    void conElCircuitoDePagosAbiertoLaOrdenQuedaPendienteYSeAtiendeAlCerrarse() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_circuito_pagos"),
                "--ticketera.resiliencia.pagos.intentos-maximos=1",
                "--ticketera.resiliencia.pagos.ventana=2",
                "--ticketera.resiliencia.pagos.minimo-llamadas=2",
                "--ticketera.resiliencia.pagos.espera-abierto=4s",
                "--ticketera.resiliencia.pagos.llamadas-prueba=1")) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            ProteccionDeLlamadas proteccion = contexto.getBean("proteccionDePagos", ProteccionDeLlamadas.class);
            UUID primera = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            UUID segunda = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            UUID tercera = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            COBROS.primero(primera.toString(), callar());
            COBROS.primero(segunda.toString(), callar());

            tareas(contexto).pedirCobros();

            assertFalse(proteccion.disponible(), "dos fallas en una ventana de dos abren el circuito");
            assertEquals(1, llamadas("CobrarOrden", primera));
            assertEquals(1, llamadas("CobrarOrden", segunda));
            assertEquals(0, llamadas("CobrarOrden", tercera), "con el circuito abierto la pasada se cortó");
            assertFalse(cobroSolicitado(jdbc, tercera));
            assertEquals("PENDIENTE_PAGO", estado(jdbc, tercera));

            tareas(contexto).pedirCobros();

            assertEquals(0, llamadas("CobrarOrden", tercera), "la pasada siguiente ni siquiera consulta");

            long limite = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (!proteccion.disponible() && System.nanoTime() < limite) {
                Thread.sleep(50);
            }
            assertTrue(proteccion.disponible(), "pasada la espera el circuito deja pasar una llamada de prueba");

            tareas(contexto).pedirCobros();

            assertEquals(2, llamadas("CobrarOrden", primera));
            assertEquals(2, llamadas("CobrarOrden", segunda));
            assertEquals(1, llamadas("CobrarOrden", tercera));
            assertTrue(cobroSolicitado(jdbc, primera));
            assertTrue(cobroSolicitado(jdbc, segunda));
            assertTrue(cobroSolicitado(jdbc, tercera));
        }
    }

    /** elRechazoConLiberacionPendienteSeReintenta verifica el rechazo guardado aunque Inventario no conteste */
    @Test
    void elRechazoConLiberacionPendienteSeReintenta() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_rechazo"),
                "--ticketera.resiliencia.inventario.intentos-maximos=1")) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            String reserva = reservaDe(jdbc, orden);
            LIBERACIONES.primero(reserva, caer(io.grpc.Status.Code.UNAVAILABLE));

            Optional<EstadoOrden> alRechazar = saga(contexto).alRechazarPago(orden, "FONDOS_INSUFICIENTES");

            assertEquals(Optional.of(EstadoOrden.RECHAZADA), alRechazar);
            assertTrue(liberacionPendiente(jdbc, orden));
            tareas(contexto).retomarDetenidas();
            assertFalse(liberacionPendiente(jdbc, orden));
            assertEquals("RECHAZADA", estado(jdbc, orden));
            assertEquals(2, llamadas("LiberarReserva", reserva));
        }
    }

    /** unPagoTardioSeCompensa verifica que el pago que llega después de expirar se revierta y se libere el asiento */
    @Test
    void unPagoTardioSeCompensa() throws Exception {
        try (ConfigurableApplicationContext contexto = monolito(nuevaBase("saga_tardio"))) {
            JdbcClient jdbc = contexto.getBean(JdbcClient.class);
            UUID orden = insertarOrden(jdbc, UUID.randomUUID(), "PENDIENTE_PAGO");
            String reserva = reservaDe(jdbc, orden);

            assertEquals(Optional.of(EstadoOrden.EXPIRADA), saga(contexto).alExpirarReserva(UUID.fromString(reserva)));
            assertEquals(Optional.of(EstadoOrden.COMPENSADA), saga(contexto).alAprobarPago(orden));

            assertEquals(1, llamadas("RevertirPago", orden));
            assertEquals(1, llamadas("LiberarReserva", reserva));
            assertEquals(0, llamadas("ConfirmarReserva", reserva));
            assertEquals("RESERVA_EXPIRADA,PAGO_TARDIO,PAGO_REVERTIDO", motivos(jdbc, orden));
        }
    }

    /** sinPago responde que la orden no tiene pago, como lo hace el servicio de Pagos */
    private static Consumer<StreamObserver<ConsultarPagoResponse>> sinPago() {
        return salida -> salida.onError(ErroresGrpc.crear(
                com.google.rpc.Code.NOT_FOUND, "PAGO_NO_ENCONTRADO", "la orden no tiene pago"));
    }

    /** pago arma el pago de una orden con el estado recibido */
    private static Pago pago(String orden, EstadoPago estado) {
        return Pago.newBuilder().setPagoId(UUID.randomUUID().toString()).setOrdenId(orden).setEstado(estado).build();
    }

    /** saga devuelve el orquestador del monolito en marcha */
    private static OrquestadorDeCompra saga(ConfigurableApplicationContext contexto) {
        return contexto.getBean(OrquestadorDeCompra.class);
    }

    /** tareas devuelve las tareas de la Saga, que la prueba ejecuta a mano */
    private static TareasDeLaSaga tareas(ConfigurableApplicationContext contexto) {
        return contexto.getBean(TareasDeLaSaga.class);
    }

    /** llamadas cuenta las llamadas del método que recibieron los servidores para esa orden o esa reserva */
    private static long llamadas(String metodo, Object id) {
        return LLAMADAS.stream().filter((metodo + " " + id)::equals).count();
    }

    /** insertarOrden guarda una orden con la reserva vigente en el estado recibido y devuelve su id */
    private static UUID insertarOrden(JdbcClient jdbc, UUID reserva, String estado) {
        UUID orden = UUID.randomUUID();
        jdbc.sql("INSERT INTO ordenes.ordenes (orden_id, reserva_id, comprador_id, clave_idempotencia,"
                        + " evento_id, asiento_id, moneda, total_centavos, estado, reserva_expira_en, creada_en,"
                        + " actualizada_en, correlation_id) VALUES (?, ?, 'comprador-1', ?, 'evento-1',"
                        + " 'asiento-1', 'GTQ', 80000, ?, now() + interval '5 minutes',"
                        + " now() - interval '1 minute', now() - interval '1 minute', 'compra-por-red-1')")
                .params(orden, reserva, "clave-" + orden, estado)
                .update();
        return orden;
    }

    /** reservaDe devuelve la reserva de una orden */
    private static String reservaDe(JdbcClient jdbc, UUID orden) {
        return jdbc.sql("SELECT reserva_id::text FROM ordenes.ordenes WHERE orden_id = ?").param(orden)
                .query(String.class).single();
    }

    /** estado devuelve el estado guardado de una orden */
    private static String estado(JdbcClient jdbc, UUID orden) {
        return jdbc.sql("SELECT estado FROM ordenes.ordenes WHERE orden_id = ?").param(orden)
                .query(String.class).single();
    }

    /** cobroSolicitado indica si la orden ya tiene anotado el cobro pedido */
    private static boolean cobroSolicitado(JdbcClient jdbc, UUID orden) {
        return jdbc.sql("SELECT cobro_solicitado_en IS NOT NULL FROM ordenes.ordenes WHERE orden_id = ?")
                .param(orden).query(Boolean.class).single();
    }

    /** liberacionPendiente indica si la orden sigue con la liberación del asiento pendiente */
    private static boolean liberacionPendiente(JdbcClient jdbc, UUID orden) {
        return jdbc.sql("SELECT liberacion_pendiente FROM ordenes.ordenes WHERE orden_id = ?")
                .param(orden).query(Boolean.class).single();
    }

    /** pasos devuelve los estados a los que llegó la orden, en orden */
    private static String pasos(JdbcClient jdbc, UUID orden) {
        return jdbc.sql("SELECT string_agg(hacia, ',' ORDER BY id) FROM ordenes.saga_pasos WHERE orden_id = ?")
                .param(orden).query(String.class).single();
    }

    /** motivos devuelve el motivo de cada paso de la orden, en orden */
    private static String motivos(JdbcClient jdbc, UUID orden) {
        return jdbc.sql("SELECT string_agg(motivo, ',' ORDER BY id) FROM ordenes.saga_pasos WHERE orden_id = ?")
                .param(orden).query(String.class).single();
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
        return DriverManager.getConnection("jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(5432) + "/" + base, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** monolito arranca la aplicación real con los dos destinos por grpc, plazos cortos y tareas sin disparar */
    private static ConfigurableApplicationContext monolito(String base, String... adicionales) {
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
                "--ticketera.eventos.registro-url=http://127.0.0.1:1",
                "--ticketera.inventario.destino=grpc",
                "--ticketera.inventario.grpc.direccion=dns:///127.0.0.1:" + inventario.getPort(),
                "--ticketera.inventario.grpc.plazo-confirmar=300ms",
                "--ticketera.inventario.grpc.plazo-liberar=300ms",
                "--ticketera.inventario.grpc.plazo-obtener-vigente=300ms",
                "--ticketera.pagos.destino=grpc",
                "--ticketera.pagos.grpc.direccion=dns:///127.0.0.1:" + pagos.getPort(),
                "--ticketera.pagos.grpc.plazo-cobrar=300ms",
                "--ticketera.pagos.grpc.plazo-revertir=300ms",
                "--ticketera.pagos.grpc.plazo-consultar=300ms",
                "--ticketera.ordenes.saga.intervalo-cobros=PT1H",
                "--ticketera.ordenes.saga.intervalo-recuperacion=PT1H",
                "--ticketera.ordenes.saga.detenida-tras=PT0S"));
        argumentos.addAll(List.of(adicionales));
        return new SpringApplicationBuilder(Aplicacion.class)
                .initializers(SinClasesDePrueba::en)
                .run(argumentos.toArray(String[]::new));
    }
}
