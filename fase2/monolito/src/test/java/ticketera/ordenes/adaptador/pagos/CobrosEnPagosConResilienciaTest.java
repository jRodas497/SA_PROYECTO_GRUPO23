package ticketera.ordenes.adaptador.pagos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.resiliencia.ParametrosDeResiliencia;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;
import ticketera.plataforma.seguridad.RegistroCapturado;
import ticketera.v1.CobrarOrdenRequest;
import ticketera.v1.CobrarOrdenResponse;
import ticketera.v1.ConsultarPagoRequest;
import ticketera.v1.ConsultarPagoResponse;
import ticketera.v1.EstadoPago;
import ticketera.v1.Pago;
import ticketera.v1.PagosServiceGrpc;
import ticketera.v1.ResultadoReversion;
import ticketera.v1.RevertirPagoRequest;
import ticketera.v1.RevertirPagoResponse;

/**
 * CobrosEnPagosConResilienciaTest prueba el decorador de Pagos contra un servidor en proceso que no es el servicio
 * real: los reintentos, el circuito, el bulkhead y que lo que el servicio responde como negocio no cuenta como falla
 */
class CobrosEnPagosConResilienciaTest {

    /** PLAZOS son largos para que ninguna llamada de la prueba venza por su plazo */
    private static final CobrosEnPagosRemoto.Plazos PLAZOS = new CobrosEnPagosRemoto.Plazos(
            Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(2));

    private final PagosFalso pagos = new PagosFalso();
    private final ExecutorService hilos = Executors.newCachedThreadPool();
    private final AtomicInteger cobros = new AtomicInteger();
    private final AtomicInteger consultas = new AtomicInteger();
    private final AtomicInteger reversiones = new AtomicInteger();

    private Server servidor;
    private ManagedChannel canal;
    private ProteccionDeLlamadas proteccion;
    private CobrosEnPagosConResiliencia cliente;

    /** arrancar levanta el servidor en proceso y arma el decorador sin reintentos y con un circuito de ventana corta */
    @BeforeEach
    void arrancar() throws IOException {
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre).addService(pagos).build().start();
        canal = InProcessChannelBuilder.forName(nombre).build();
        armar(parametros(1, 4, 2));
    }

    /** armar cierra la protección anterior, si hay, y crea el decorador con los parámetros indicados */
    private void armar(ParametrosDeResiliencia parametros) {
        if (proteccion != null) {
            proteccion.cerrar();
        }
        proteccion = new ProteccionDeLlamadas("pagos", parametros, CircuitBreakerRegistry.ofDefaults(),
                BulkheadRegistry.ofDefaults(), RetryRegistry.ofDefaults(),
                ReversionSinPago.class::isInstance,
                CobrosEnPagosConResiliencia::esReintentable, PagosSinRespuesta::new);
        cliente = new CobrosEnPagosConResiliencia(new CobrosEnPagosRemoto(canal, PLAZOS), proteccion);
    }

    /** parametros arma valores cortos con los intentos, la ventana y el mínimo de llamadas indicados */
    private static ParametrosDeResiliencia parametros(int intentos, int ventana, int minimo) {
        return new ParametrosDeResiliencia(intentos, Duration.ofMillis(10), 2.0, 0.5, ventana, minimo, 50, 50,
                Duration.ofMillis(150), Duration.ofMillis(400), 2, 2, Duration.ZERO);
    }

    /** detener cierra la protección, el canal y el servidor */
    @AfterEach
    void detener() {
        hilos.shutdownNow();
        proteccion.cerrar();
        canal.shutdownNow();
        servidor.shutdownNow();
    }

    /** elDecoradorEnvuelveAlClienteRemotoYDelegaLasDosOperaciones verifica el cliente envuelto y cada delegación */
    @Test
    void elDecoradorEnvuelveAlClienteRemotoYDelegaLasDosOperaciones() {
        pagos.alCobrar = (entrada, salida) -> responder(salida,
                CobrarOrdenResponse.newBuilder().setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).setCreado(true).build());
        pagos.alRevertir = (entrada, salida) -> responder(salida, RevertirPagoResponse.newBuilder()
                .setResultado(ResultadoReversion.RESULTADO_REVERSION_REVERTIDO).build());

        cliente.cobrar(orden());
        cliente.revertir(UUID.randomUUID());

        assertInstanceOf(CobrosEnPagosRemoto.class, cliente.envuelto());
        assertEquals(1, cobros.get());
        assertEquals(1, reversiones.get());
        assertEquals(0, consultas.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
    }

    /** pagosCaidoAbreElCircuitoYLaLlamadaSiguienteNoLlegaAlServidor verifica el rechazo sin tocar la red */
    @Test
    void pagosCaidoAbreElCircuitoYLaLlamadaSiguienteNoLlegaAlServidor() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        for (int i = 0; i < 2; i++) {
            assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        }
        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
        assertEquals(2, cobros.get());
        assertEquals(2, consultas.get());

        PagosSinRespuesta rechazada = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

        assertEquals(Status.Code.UNAVAILABLE, rechazada.codigo());
        assertInstanceOf(CallNotPermittedException.class, rechazada.getCause());
        assertEquals(2, cobros.get(), "el cobro rechazado por el circuito no llegó al servidor");
        assertEquals(2, consultas.get(), "tampoco la consulta");
        assertThrows(PagosSinRespuesta.class, () -> cliente.revertir(UUID.randomUUID()));
        assertEquals(0, reversiones.get());
    }

    /** laDisponibilidadSigueAlCircuitoDePagos verifica que solo el circuito abierto deja a Pagos no disponible */
    @Test
    void laDisponibilidadSigueAlCircuitoDePagos() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        assertTrue(cliente.disponible(), "con el circuito cerrado");
        assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        assertTrue(cliente.disponible(), "una falla aislada no lo abre");
        assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
        assertFalse(cliente.disponible(), "con el circuito abierto");

        esperar(() -> proteccion.estadoDelCircuito() == CircuitBreaker.State.HALF_OPEN);
        assertTrue(cliente.disponible(), "el semiabierto deja pasar las llamadas de prueba");
    }

    /** pagosLentoAbrePorLlamadasLentasAunqueResponda verifica el umbral de más de un segundo, aquí 150 ms */
    @Test
    void pagosLentoAbrePorLlamadasLentasAunqueResponda() {
        pagos.alCobrar = (entrada, salida) -> {
            dormir(Duration.ofMillis(300));
            responder(salida, CobrarOrdenResponse.newBuilder()
                    .setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).setCreado(true).build());
        };

        for (int i = 0; i < 2; i++) {
            cliente.cobrar(orden());
        }

        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
        assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        assertEquals(2, cobros.get());
    }

    /** elSemiabiertoRecuperaCuandoPagosVuelve verifica el paso de abierto a cerrado con las llamadas de prueba */
    @Test
    void elSemiabiertoRecuperaCuandoPagosVuelve() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        for (int i = 0; i < 2; i++) {
            assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        }
        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
        pagos.alCobrar = (entrada, salida) -> responder(salida,
                CobrarOrdenResponse.newBuilder().setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).setCreado(true).build());

        esperar(() -> proteccion.estadoDelCircuito() == CircuitBreaker.State.HALF_OPEN);
        assertTrue(proteccion.disponible());
        int antes = cobros.get();
        for (int i = 0; i < 2; i++) {
            cliente.cobrar(orden());
        }

        assertEquals(antes + 2, cobros.get(), "las llamadas de prueba sí llegan al servidor");
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
        cliente.cobrar(orden());
        assertEquals(antes + 3, cobros.get());
    }

    /** loQueElServicioResponderComoNegocioNoAbreElCircuito verifica ReversionSinPago y COBRO_DISTINTO */
    @Test
    void loQueElServicioResponderComoNegocioNoAbreElCircuito() {
        pagos.alRevertir = (entrada, salida) -> responder(salida, RevertirPagoResponse.newBuilder()
                .setResultado(ResultadoReversion.RESULTADO_REVERSION_SIN_PAGO_APROBADO).build());
        pagos.alCobrar = (entrada, salida) -> salida.onError(ErroresGrpc.crear(
                com.google.rpc.Code.FAILED_PRECONDITION, "COBRO_DISTINTO", "otro monto"));

        try (RegistroCapturado registro = new RegistroCapturado(ProteccionDeLlamadas.class.getName())) {
            for (int i = 0; i < 6; i++) {
                assertThrows(ReversionSinPago.class, () -> cliente.revertir(UUID.randomUUID()));
                cliente.cobrar(orden());
            }

            assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
            assertEquals(List.of(), registro.todos());
        }
        assertEquals(6, reversiones.get());
        assertEquals(6, cobros.get());
    }

    /** elBulkheadLlenoRespondeSinEsperarNiLlegarAlServidor verifica RESOURCE_EXHAUSTED sin reintento y el contador */
    @Test
    void elBulkheadLlenoRespondeSinEsperarNiLlegarAlServidor() throws Exception {
        armar(parametros(2, 4, 2));
        CountDownLatch soltar = new CountDownLatch(1);
        pagos.alCobrar = (entrada, salida) -> {
            esperar(soltar);
            responder(salida, CobrarOrdenResponse.newBuilder()
                    .setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).setCreado(true).build());
        };
        Future<?> primera = hilos.submit(() -> cliente.cobrar(orden()));
        Future<?> segunda = hilos.submit(() -> cliente.cobrar(orden()));
        esperar(() -> cobros.get() == 2);

        long inicio = System.nanoTime();
        PagosSinRespuesta rechazada = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        Duration duracion = Duration.ofNanos(System.nanoTime() - inicio);

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, rechazada.codigo());
        assertInstanceOf(BulkheadFullException.class, rechazada.getCause());
        assertTrue(duracion.compareTo(Duration.ofMillis(250)) < 0, "respondió en " + duracion);
        assertEquals(2, cobros.get(), "la llamada rechazada no llegó al servidor");
        assertEquals(1, proteccion.rechazosDelBulkhead());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
        soltar.countDown();
        primera.get(5, TimeUnit.SECONDS);
        segunda.get(5, TimeUnit.SECONDS);
        cliente.cobrar(orden());
        assertEquals(3, cobros.get());
    }

    /** unaFallaEscribeUnSoloWarnConLaOperacionYElCodigoSinTraza verifica el registro de una llamada fallida */
    @Test
    void unaFallaEscribeUnSoloWarnConLaOperacionYElCodigoSinTraza() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        try (RegistroCapturado registro = new RegistroCapturado(ProteccionDeLlamadas.class.getName())) {
            assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            assertEquals("CobrarOrden", valor(avisos.getFirst(), "operacion"));
            assertEquals("UNAVAILABLE", valor(avisos.getFirst(), "codigo"));
            assertEquals(1, valor(avisos.getFirst(), "intentos"));
            assertEquals("CLOSED", valor(avisos.getFirst(), "circuito"));
            assertNull(avisos.getFirst().getThrowableProxy());
        }
    }

    /** unCobroQueFallaUnaVezYLuegoRespondeTieneExitoSinWarn verifica el reintento que se recupera */
    @Test
    void unCobroQueFallaUnaVezYLuegoRespondeTieneExitoSinWarn() {
        armar(parametros(2, 10, 10));
        pagos.alCobrar = (entrada, salida) -> {
            if (cobros.get() == 1) {
                salida.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            responder(salida, CobrarOrdenResponse.newBuilder()
                    .setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).setCreado(true).build());
        };
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        try (RegistroCapturado registro = new RegistroCapturado(ProteccionDeLlamadas.class.getName())) {
            cliente.cobrar(orden());

            assertEquals(List.of(), registro.todos());
        }
        assertEquals(2, cobros.get());
        assertEquals(1, consultas.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
    }

    /** unCobroQueFallaDosVecesLanzaPagosSinRespuestaConUnSoloWarn verifica el WARN al agotar los intentos */
    @Test
    void unCobroQueFallaDosVecesLanzaPagosSinRespuestaConUnSoloWarn() {
        armar(parametros(2, 10, 10));
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        try (RegistroCapturado registro = new RegistroCapturado(ProteccionDeLlamadas.class.getName())) {
            PagosSinRespuesta sinRespuesta = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

            assertEquals(Status.Code.UNAVAILABLE, sinRespuesta.codigo());
            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            assertEquals(2, valor(avisos.getFirst(), "intentos"));
            assertEquals("CobrarOrden", valor(avisos.getFirst(), "operacion"));
            assertEquals("UNAVAILABLE", valor(avisos.getFirst(), "codigo"));
        }
        assertEquals(2, cobros.get());
        assertEquals(2, consultas.get());
    }

    /** unaReversionSinRespuestaTambienSeReintentaYTerminaRevertida verifica el reintento de una operación idempotente */
    @Test
    void unaReversionSinRespuestaTambienSeReintentaYTerminaRevertida() {
        armar(parametros(2, 10, 10));
        pagos.alRevertir = (entrada, salida) -> {
            if (reversiones.get() == 1) {
                salida.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            responder(salida, RevertirPagoResponse.newBuilder()
                    .setResultado(ResultadoReversion.RESULTADO_REVERSION_REVERTIDO).build());
        };
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        cliente.revertir(UUID.randomUUID());

        assertEquals(2, reversiones.get());
        assertEquals(1, consultas.get());
    }

    /** conUnSoloIntentoUnaFallaNoSeReintenta verifica que intentos-maximos igual a uno apaga los reintentos */
    @Test
    void conUnSoloIntentoUnaFallaNoSeReintenta() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

        assertEquals(1, cobros.get());
        assertEquals(1, consultas.get());
    }

    /** reversionSinPagoYCobroDistintoSeIntentanUnaVezSinWarn verifica que el negocio no se reintenta ni abre el circuito */
    @Test
    void reversionSinPagoYCobroDistintoSeIntentanUnaVezSinWarn() {
        armar(parametros(2, 4, 2));
        pagos.alRevertir = (entrada, salida) -> responder(salida, RevertirPagoResponse.newBuilder()
                .setResultado(ResultadoReversion.RESULTADO_REVERSION_SIN_PAGO_APROBADO).build());
        pagos.alCobrar = (entrada, salida) -> salida.onError(ErroresGrpc.crear(
                com.google.rpc.Code.FAILED_PRECONDITION, "COBRO_DISTINTO", "otro monto"));

        try (RegistroCapturado registro = new RegistroCapturado(ProteccionDeLlamadas.class.getName())) {
            assertThrows(ReversionSinPago.class, () -> cliente.revertir(UUID.randomUUID()));
            cliente.cobrar(orden());

            assertEquals(List.of(), registro.todos());
        }
        assertEquals(1, reversiones.get());
        assertEquals(1, cobros.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
    }

    /** unRechazoPorSaturacionDePagosNoSeReintentaNiSeConsulta verifica RESOURCE_EXHAUSTED que devuelve Pagos */
    @Test
    void unRechazoPorSaturacionDePagosNoSeReintentaNiSeConsulta() {
        armar(parametros(2, 10, 10));
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.RESOURCE_EXHAUSTED.asRuntimeException());

        try (RegistroCapturado registro = new RegistroCapturado(ProteccionDeLlamadas.class.getName())) {
            PagosSinRespuesta sinRespuesta = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

            assertEquals(Status.Code.RESOURCE_EXHAUSTED, sinRespuesta.codigo());
            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            assertEquals(1, valor(avisos.getFirst(), "intentos"));
            assertEquals("RESOURCE_EXHAUSTED", valor(avisos.getFirst(), "codigo"));
        }
        assertEquals(1, cobros.get());
        assertEquals(0, consultas.get());
    }

    /** siElCircuitoSeAbreEnElPrimerIntentoElSegundoNoLlegaAlServidor verifica el rechazo local tras una falla real */
    @Test
    void siElCircuitoSeAbreEnElPrimerIntentoElSegundoNoLlegaAlServidor() {
        armar(parametros(2, 1, 1));
        pagos.alCobrar = (entrada, salida) -> salida.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        try (RegistroCapturado registro = new RegistroCapturado(ProteccionDeLlamadas.class.getName())) {
            PagosSinRespuesta rechazada = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

            assertEquals(Status.Code.UNAVAILABLE, rechazada.codigo());
            assertInstanceOf(CallNotPermittedException.class, rechazada.getCause());
            List<ILoggingEvent> fallas = registro.eventos(Level.WARN).stream()
                    .filter(evento -> evento.getKeyValuePairs().stream().anyMatch(par -> par.key.equals("operacion")))
                    .toList();
            assertEquals(1, fallas.size());
            assertEquals("DEADLINE_EXCEEDED", valor(fallas.getFirst(), "codigo"));
            assertEquals(1, valor(fallas.getFirst(), "intentos"), "el rechazado por el circuito no cuenta");
            assertEquals("OPEN", valor(fallas.getFirst(), "circuito"));
        }
        assertEquals(1, cobros.get(), "el segundo intento no llegó al servidor");
        assertEquals(1, consultas.get());
    }

    /** orden arma una orden de prueba con un monto cualquiera */
    private static Orden orden() {
        return Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1",
                new Dinero("GTQ", 80_000), Instant.ofEpochSecond(1_800_000_600L),
                Instant.ofEpochSecond(1_800_000_000L));
    }

    /** pago arma el pago de una orden en el estado indicado */
    private static Pago pago(EstadoPago estado) {
        return Pago.newBuilder().setPagoId(UUID.randomUUID().toString()).setEstado(estado).build();
    }

    /** responder envía una respuesta y termina la llamada */
    private static <T> void responder(StreamObserver<T> salida, T respuesta) {
        salida.onNext(respuesta);
        salida.onCompleted();
    }

    /** valor lee el campo estructurado de un registro */
    private static Object valor(ILoggingEvent evento, String clave) {
        return evento.getKeyValuePairs().stream()
                .filter(par -> par.key.equals(clave))
                .map(par -> par.value)
                .findFirst()
                .orElseThrow(() -> new AssertionError("el registro no trae " + clave));
    }

    /** dormir espera sin lanzar excepciones comprobadas */
    private static void dormir(Duration duracion) {
        try {
            Thread.sleep(duracion);
        } catch (InterruptedException interrumpido) {
            Thread.currentThread().interrupt();
        }
    }

    /** esperar bloquea hasta que se libere el cierre o venza el límite de la prueba */
    private static void esperar(CountDownLatch cierre) {
        try {
            cierre.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrumpido) {
            Thread.currentThread().interrupt();
        }
    }

    /** esperar repite la condición hasta que se cumple o pasan cinco segundos */
    private static void esperar(BooleanSupplier condicion) {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < limite) {
            try {
                if (condicion.getAsBoolean()) {
                    return;
                }
            } catch (ConcurrentModificationException lecturaCruzada) {
                dormir(Duration.ofMillis(5));
                continue;
            }
            dormir(Duration.ofMillis(10));
        }
        fail("no se cumplió la condición en cinco segundos");
    }

    /** PagosFalso cuenta cada llamada y hace lo que diga la prueba; si no dice nada, responde con error interno */
    private final class PagosFalso extends PagosServiceGrpc.PagosServiceImplBase {

        private volatile BiConsumer<CobrarOrdenRequest, StreamObserver<CobrarOrdenResponse>> alCobrar =
                (entrada, salida) -> salida.onError(Status.INTERNAL.asRuntimeException());
        private volatile BiConsumer<ConsultarPagoRequest, StreamObserver<ConsultarPagoResponse>> alConsultar =
                (entrada, salida) -> salida.onError(Status.INTERNAL.asRuntimeException());
        private volatile BiConsumer<RevertirPagoRequest, StreamObserver<RevertirPagoResponse>> alRevertir =
                (entrada, salida) -> salida.onError(Status.INTERNAL.asRuntimeException());

        /** cobrarOrden cuenta la llamada y responde lo que diga alCobrar */
        @Override
        public void cobrarOrden(CobrarOrdenRequest entrada, StreamObserver<CobrarOrdenResponse> salida) {
            cobros.incrementAndGet();
            alCobrar.accept(entrada, salida);
        }

        /** consultarPago cuenta la llamada y responde lo que diga alConsultar */
        @Override
        public void consultarPago(ConsultarPagoRequest entrada, StreamObserver<ConsultarPagoResponse> salida) {
            consultas.incrementAndGet();
            alConsultar.accept(entrada, salida);
        }

        /** revertirPago cuenta la llamada y responde lo que diga alRevertir */
        @Override
        public void revertirPago(RevertirPagoRequest entrada, StreamObserver<RevertirPagoResponse> salida) {
            reversiones.incrementAndGet();
            alRevertir.accept(entrada, salida);
        }
    }
}
