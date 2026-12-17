package ticketera.ordenes.adaptador.inventario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.google.protobuf.Timestamp;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.Confirmacion;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.ReservaVigente;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.resiliencia.ParametrosDeResiliencia;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;
import ticketera.plataforma.seguridad.RegistroCapturado;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.LiberarReservaResponse;
import ticketera.v1.ObtenerReservaVigenteRequest;
import ticketera.v1.ObtenerReservaVigenteResponse;
import ticketera.v1.ResultadoConfirmacion;
import ticketera.v1.ResultadoLiberacion;

/**
 * ReservasEnInventarioConResilienciaTest prueba el decorador de Inventario contra un servidor en proceso que no es el
 * servicio real: los reintentos, el circuito, el bulkhead y que un rechazo de dominio no cuenta como falla
 */
class ReservasEnInventarioConResilienciaTest {

    /** PLAZOS son largos para que ninguna llamada de la prueba venza por su plazo */
    private static final ReservasEnInventarioRemoto.Plazos PLAZOS = new ReservasEnInventarioRemoto.Plazos(
            Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5));

    /** RESERVA es la reserva que usan todas las pruebas */
    private static final UUID RESERVA = UUID.fromString("22222222-2222-4222-8222-222222222222");

    /** ORDEN es la orden que usan todas las pruebas */
    private static final UUID ORDEN = UUID.fromString("10000000-0000-4000-8000-000000000001");

    private final InventarioFalso inventario = new InventarioFalso();
    private final ExecutorService hilos = Executors.newCachedThreadPool();
    private final AtomicInteger obtenciones = new AtomicInteger();
    private final AtomicInteger confirmaciones = new AtomicInteger();
    private final AtomicInteger liberaciones = new AtomicInteger();

    private Server servidor;
    private ManagedChannel canal;
    private ProteccionDeLlamadas proteccion;
    private ReservasEnInventarioConResiliencia cliente;

    /** arrancar levanta el servidor en proceso y arma el decorador sin reintentos y con un circuito de ventana corta */
    @BeforeEach
    void arrancar() throws IOException {
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre).addService(inventario).build().start();
        canal = InProcessChannelBuilder.forName(nombre).build();
        armar(parametros(1, 4, 2));
    }

    /** detener cierra la protección, el canal y el servidor */
    @AfterEach
    void detener() {
        hilos.shutdownNow();
        proteccion.cerrar();
        canal.shutdownNow();
        servidor.shutdownNow();
    }

    /** armar cierra la protección anterior, si hay, y crea el decorador con los parámetros indicados */
    private void armar(ParametrosDeResiliencia parametros) {
        if (proteccion != null) {
            proteccion.cerrar();
        }
        proteccion = new ProteccionDeLlamadas("inventario", parametros, CircuitBreakerRegistry.ofDefaults(),
                BulkheadRegistry.ofDefaults(), RetryRegistry.ofDefaults(),
                ReservasEnInventarioConResiliencia::esResultadoDeNegocio,
                ReservasEnInventarioConResiliencia::esReintentable, InventarioSinRespuesta::new);
        cliente = new ReservasEnInventarioConResiliencia(new ReservasEnInventarioRemoto(canal, PLAZOS), proteccion);
    }

    /** parametros arma valores cortos con los intentos, la ventana y el mínimo de llamadas indicados */
    private static ParametrosDeResiliencia parametros(int intentos, int ventana, int minimo) {
        return new ParametrosDeResiliencia(intentos, Duration.ofMillis(10), 2.0, 0.5, ventana, minimo, 50, 50,
                Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 2, Duration.ZERO);
    }

    /** elDecoradorEnvuelveAlClienteRemotoYDelegaLasTresOperaciones verifica el cliente envuelto y cada delegación */
    @Test
    void elDecoradorEnvuelveAlClienteRemotoYDelegaLasTresOperaciones() {
        inventario.alObtener = salida -> responder(salida, vigente());
        inventario.alConfirmar = salida -> responder(salida, ConfirmarReservaResponse.newBuilder()
                .setResultado(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA).build());
        inventario.alLiberar = salida -> responder(salida, LiberarReservaResponse.newBuilder()
                .setResultado(ResultadoLiberacion.RESULTADO_LIBERACION_LIBERADA).build());

        ReservaVigente reserva = cliente.obtenerVigente(RESERVA, "comprador-1");
        Confirmacion confirmacion = cliente.confirmar(RESERVA, ORDEN);
        cliente.liberar(RESERVA);

        assertInstanceOf(ReservasEnInventarioRemoto.class, cliente.envuelto());
        assertEquals(RESERVA, reserva.reservaId());
        assertEquals(Confirmacion.CONFIRMADA, confirmacion);
        assertEquals(1, obtenciones.get());
        assertEquals(1, confirmaciones.get());
        assertEquals(1, liberaciones.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
    }

    /** unaFallaQueSeRecuperaEnElSegundoIntentoNoEscribeWarnEnNingunaOperacion verifica las tres operaciones */
    @Test
    void unaFallaQueSeRecuperaEnElSegundoIntentoNoEscribeWarnEnNingunaOperacion() {
        armar(parametros(2, 10, 10));
        inventario.alObtener = salida -> {
            if (obtenciones.get() == 1) {
                salida.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            responder(salida, vigente());
        };
        inventario.alConfirmar = salida -> {
            if (confirmaciones.get() == 1) {
                salida.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
                return;
            }
            responder(salida, ConfirmarReservaResponse.newBuilder()
                    .setResultado(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA).build());
        };
        inventario.alLiberar = salida -> {
            if (liberaciones.get() == 1) {
                salida.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            responder(salida, LiberarReservaResponse.newBuilder()
                    .setResultado(ResultadoLiberacion.RESULTADO_LIBERACION_YA_LIBRE).build());
        };

        try (RegistroCapturado registro = registro()) {
            assertEquals(RESERVA, cliente.obtenerVigente(RESERVA, "comprador-1").reservaId());
            assertEquals(Confirmacion.CONFIRMADA, cliente.confirmar(RESERVA, ORDEN));
            cliente.liberar(RESERVA);

            assertEquals(List.of(), registro.todos());
        }
        assertEquals(2, obtenciones.get());
        assertEquals(2, confirmaciones.get());
        assertEquals(2, liberaciones.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
    }

    /** dosFallasDanInventarioSinRespuestaConUnSoloWarnYDosIntentos verifica el WARN al agotar los intentos */
    @Test
    void dosFallasDanInventarioSinRespuestaConUnSoloWarnYDosIntentos() {
        armar(parametros(2, 10, 10));
        inventario.alConfirmar = salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        try (RegistroCapturado registro = registro()) {
            InventarioSinRespuesta falla = assertThrows(InventarioSinRespuesta.class,
                    () -> cliente.confirmar(RESERVA, ORDEN));

            assertEquals(Status.Code.UNAVAILABLE, falla.codigo());
            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            assertEquals("inventario", valor(avisos.getFirst(), "servicio"));
            assertEquals("ConfirmarReserva", valor(avisos.getFirst(), "operacion"));
            assertEquals("UNAVAILABLE", valor(avisos.getFirst(), "codigo"));
            assertEquals(2, valor(avisos.getFirst(), "intentos"));
            assertNull(avisos.getFirst().getThrowableProxy());
        }
        assertEquals(2, confirmaciones.get());
    }

    /** unRechazoDeDominioSeIntentaUnaVezSinWarnYNoAbreElCircuito verifica cada rechazo definitivo de Inventario */
    @ParameterizedTest
    @CsvSource({
            "INVALID_ARGUMENT, ARGUMENTO_INVALIDO",
            "NOT_FOUND, NO_ENCONTRADO",
            "FAILED_PRECONDITION, RESERVA_NO_VIGENTE",
            "INTERNAL, TRANSICION_INVALIDA"})
    void unRechazoDeDominioSeIntentaUnaVezSinWarnYNoAbreElCircuito(com.google.rpc.Code codigo, String razon) {
        armar(parametros(2, 4, 2));
        inventario.fallarCon(ErroresGrpc.crear(codigo, razon, "rechazo"));

        try (RegistroCapturado registro = registro()) {
            for (int i = 0; i < 3; i++) {
                assertThrows(ErrorOrdenes.class, () -> cliente.obtenerVigente(RESERVA, "comprador-1"));
                assertThrows(ErrorOrdenes.class, () -> cliente.confirmar(RESERVA, ORDEN));
                assertThrows(ErrorOrdenes.class, () -> cliente.liberar(RESERVA));
            }

            assertEquals(List.of(), registro.todos());
        }
        assertEquals(3, obtenciones.get());
        assertEquals(3, confirmaciones.get());
        assertEquals(3, liberaciones.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
    }

    /** unaConfirmacionNoVigenteEsUnResultadoYNoUnaFalla verifica la respuesta de negocio que no es excepción */
    @Test
    void unaConfirmacionNoVigenteEsUnResultadoYNoUnaFalla() {
        armar(parametros(2, 4, 2));
        inventario.alConfirmar = salida -> responder(salida, ConfirmarReservaResponse.newBuilder()
                .setResultado(ResultadoConfirmacion.RESULTADO_CONFIRMACION_NO_VIGENTE).build());

        try (RegistroCapturado registro = registro()) {
            for (int i = 0; i < 6; i++) {
                assertEquals(Confirmacion.NO_VIGENTE, cliente.confirmar(RESERVA, ORDEN));
            }

            assertEquals(List.of(), registro.todos());
        }
        assertEquals(6, confirmaciones.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
    }

    /** unaFallaInesperadaCuentaComoFallaYNoSeReintenta verifica que un error sin respuesta definitiva no se repite */
    @Test
    void unaFallaInesperadaCuentaComoFallaYNoSeReintenta() {
        armar(parametros(2, 10, 10));
        inventario.alConfirmar = salida -> salida.onError(Status.INTERNAL.asRuntimeException());

        try (RegistroCapturado registro = registro()) {
            assertThrows(IllegalStateException.class, () -> cliente.confirmar(RESERVA, ORDEN));

            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            assertEquals(1, valor(avisos.getFirst(), "intentos"));
        }
        assertEquals(1, confirmaciones.get());
    }

    /** unRechazoPorSaturacionDeInventarioNoSeReintenta verifica RESOURCE_EXHAUSTED que devuelve Inventario */
    @Test
    void unRechazoPorSaturacionDeInventarioNoSeReintenta() {
        armar(parametros(2, 10, 10));
        inventario.alLiberar = salida -> salida.onError(Status.RESOURCE_EXHAUSTED.asRuntimeException());

        try (RegistroCapturado registro = registro()) {
            InventarioSinRespuesta falla = assertThrows(InventarioSinRespuesta.class, () -> cliente.liberar(RESERVA));

            assertEquals(Status.Code.RESOURCE_EXHAUSTED, falla.codigo());
            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            assertEquals(1, valor(avisos.getFirst(), "intentos"));
            assertEquals("RESOURCE_EXHAUSTED", valor(avisos.getFirst(), "codigo"));
        }
        assertEquals(1, liberaciones.get());
    }

    /** conUnSoloIntentoUnaFallaNoSeReintenta verifica que intentos-maximos igual a uno apaga los reintentos */
    @Test
    void conUnSoloIntentoUnaFallaNoSeReintenta() {
        inventario.alObtener = salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException());

        assertThrows(InventarioSinRespuesta.class, () -> cliente.obtenerVigente(RESERVA, "comprador-1"));

        assertEquals(1, obtenciones.get());
    }

    /** conElCircuitoAbiertoLaLlamadaNoLlegaAlServidor verifica el rechazo local en las tres operaciones */
    @Test
    void conElCircuitoAbiertoLaLlamadaNoLlegaAlServidor() {
        inventario.alConfirmar = salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        for (int i = 0; i < 2; i++) {
            assertThrows(InventarioSinRespuesta.class, () -> cliente.confirmar(RESERVA, ORDEN));
        }
        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());

        try (RegistroCapturado registro = registro()) {
            InventarioSinRespuesta rechazada = assertThrows(InventarioSinRespuesta.class,
                    () -> cliente.confirmar(RESERVA, ORDEN));

            assertEquals(Status.Code.UNAVAILABLE, rechazada.codigo());
            assertInstanceOf(CallNotPermittedException.class, rechazada.getCause());
            assertThrows(InventarioSinRespuesta.class, () -> cliente.obtenerVigente(RESERVA, "comprador-1"));
            assertThrows(InventarioSinRespuesta.class, () -> cliente.liberar(RESERVA));
            assertEquals(List.of(), registro.eventos(Level.WARN));
        }
        assertEquals(2, confirmaciones.get(), "el circuito abierto no llega al servidor");
        assertEquals(0, obtenciones.get());
        assertEquals(0, liberaciones.get());
    }

    /** laDisponibilidadSigueAlCircuitoDeInventario verifica que solo el circuito abierto deja a Inventario no disponible */
    @Test
    void laDisponibilidadSigueAlCircuitoDeInventario() {
        armar(new ParametrosDeResiliencia(1, Duration.ofMillis(10), 2.0, 0.5, 4, 2, 50, 50, Duration.ofSeconds(5),
                Duration.ofMillis(400), 2, 2, Duration.ZERO));
        inventario.alConfirmar = salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException());
        assertTrue(cliente.disponible(), "con el circuito cerrado");
        assertThrows(InventarioSinRespuesta.class, () -> cliente.confirmar(RESERVA, ORDEN));
        assertTrue(cliente.disponible(), "una falla aislada no lo abre");
        assertThrows(InventarioSinRespuesta.class, () -> cliente.confirmar(RESERVA, ORDEN));

        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
        assertFalse(cliente.disponible(), "con el circuito abierto");

        esperar(() -> proteccion.estadoDelCircuito() == CircuitBreaker.State.HALF_OPEN);
        assertTrue(cliente.disponible(), "el semiabierto deja pasar las llamadas de prueba");
    }

    /** siElCircuitoSeAbreEnElPrimerIntentoElSegundoNoLlegaAlServidor verifica un solo WARN con el intento real */
    @Test
    void siElCircuitoSeAbreEnElPrimerIntentoElSegundoNoLlegaAlServidor() {
        armar(parametros(2, 1, 1));
        inventario.alLiberar = salida -> salida.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());

        try (RegistroCapturado registro = registro()) {
            InventarioSinRespuesta rechazada = assertThrows(InventarioSinRespuesta.class,
                    () -> cliente.liberar(RESERVA));

            assertEquals(Status.Code.UNAVAILABLE, rechazada.codigo());
            List<ILoggingEvent> fallas = registro.eventos(Level.WARN).stream()
                    .filter(evento -> evento.getKeyValuePairs().stream().anyMatch(par -> par.key.equals("operacion")))
                    .toList();
            assertEquals(1, fallas.size());
            assertEquals("LiberarReserva", valor(fallas.getFirst(), "operacion"));
            assertEquals("DEADLINE_EXCEEDED", valor(fallas.getFirst(), "codigo"));
            assertEquals(1, valor(fallas.getFirst(), "intentos"));
        }
        assertEquals(1, liberaciones.get());
    }

    /** elBulkheadLlenoRespondeSinLlegarAlServidorYSeCuenta verifica RESOURCE_EXHAUSTED local con reintentos activos */
    @Test
    void elBulkheadLlenoRespondeSinLlegarAlServidorYSeCuenta() throws Exception {
        armar(parametros(2, 4, 2));
        CountDownLatch soltar = new CountDownLatch(1);
        inventario.alConfirmar = salida -> {
            esperar(soltar);
            responder(salida, ConfirmarReservaResponse.newBuilder()
                    .setResultado(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA).build());
        };
        Future<?> primera = hilos.submit(() -> cliente.confirmar(RESERVA, ORDEN));
        Future<?> segunda = hilos.submit(() -> cliente.confirmar(RESERVA, ORDEN));
        esperar(() -> confirmaciones.get() == 2);

        InventarioSinRespuesta rechazada = assertThrows(InventarioSinRespuesta.class,
                () -> cliente.confirmar(RESERVA, ORDEN));

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, rechazada.codigo());
        assertInstanceOf(BulkheadFullException.class, rechazada.getCause());
        assertEquals(2, confirmaciones.get(), "la llamada rechazada no llegó al servidor");
        assertEquals(1, proteccion.rechazosDelBulkhead());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
        soltar.countDown();
        primera.get(5, TimeUnit.SECONDS);
        segunda.get(5, TimeUnit.SECONDS);
        assertEquals(Confirmacion.CONFIRMADA, cliente.confirmar(RESERVA, ORDEN));
    }

    /** esReintentableSoloAceptaLaFaltaDeRespuestaQueNoEsSaturacion verifica el predicado con cada código */
    @ParameterizedTest
    @CsvSource({"UNAVAILABLE, true", "DEADLINE_EXCEEDED, true", "CANCELLED, true", "RESOURCE_EXHAUSTED, false"})
    void esReintentableSoloAceptaLaFaltaDeRespuestaQueNoEsSaturacion(Status.Code codigo, boolean esperado) {
        InventarioSinRespuesta falla = new InventarioSinRespuesta("Operacion", codigo, new RuntimeException());

        assertEquals(esperado, ReservasEnInventarioConResiliencia.esReintentable(falla));
        assertFalse(ReservasEnInventarioConResiliencia.esReintentable(new IllegalStateException()));
        assertFalse(ReservasEnInventarioConResiliencia.esReintentable(
                new ErrorOrdenes(ErrorOrdenes.Motivo.NO_ENCONTRADO, "no existe")));
    }

    /** vigente arma la respuesta de una reserva vigente */
    private static ObtenerReservaVigenteResponse vigente() {
        return ObtenerReservaVigenteResponse.newBuilder()
                .setReservaId(RESERVA.toString())
                .setEventoId("evento-1")
                .setAsientoId("A-1-1")
                .setZonaId("zona-1")
                .setExpiresAt(Timestamp.newBuilder().setSeconds(1_800_000_600L))
                .build();
    }

    /** registro captura lo que escribe ProteccionDeLlamadas */
    private static RegistroCapturado registro() {
        return new RegistroCapturado(ProteccionDeLlamadas.class.getName());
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

    /** InventarioFalso cuenta cada llamada y hace lo que diga la prueba; si no dice nada, responde con error interno */
    private final class InventarioFalso extends InventarioInternoServiceGrpc.InventarioInternoServiceImplBase {

        private volatile Consumer<StreamObserver<ObtenerReservaVigenteResponse>> alObtener =
                salida -> salida.onError(Status.INTERNAL.asRuntimeException());
        private volatile Consumer<StreamObserver<ConfirmarReservaResponse>> alConfirmar =
                salida -> salida.onError(Status.INTERNAL.asRuntimeException());
        private volatile Consumer<StreamObserver<LiberarReservaResponse>> alLiberar =
                salida -> salida.onError(Status.INTERNAL.asRuntimeException());

        /** fallarCon hace que las tres operaciones terminen con el mismo error */
        void fallarCon(StatusRuntimeException error) {
            alObtener = salida -> salida.onError(error);
            alConfirmar = salida -> salida.onError(error);
            alLiberar = salida -> salida.onError(error);
        }

        /** obtenerReservaVigente cuenta la llamada y responde lo que diga alObtener */
        @Override
        public void obtenerReservaVigente(ObtenerReservaVigenteRequest entrada,
                StreamObserver<ObtenerReservaVigenteResponse> salida) {
            obtenciones.incrementAndGet();
            alObtener.accept(salida);
        }

        /** confirmarReserva cuenta la llamada y responde lo que diga alConfirmar */
        @Override
        public void confirmarReserva(ConfirmarReservaRequest entrada,
                StreamObserver<ConfirmarReservaResponse> salida) {
            confirmaciones.incrementAndGet();
            alConfirmar.accept(salida);
        }

        /** liberarReserva cuenta la llamada y responde lo que diga alLiberar */
        @Override
        public void liberarReserva(LiberarReservaRequest entrada, StreamObserver<LiberarReservaResponse> salida) {
            liberaciones.incrementAndGet();
            alLiberar.accept(salida);
        }
    }
}
