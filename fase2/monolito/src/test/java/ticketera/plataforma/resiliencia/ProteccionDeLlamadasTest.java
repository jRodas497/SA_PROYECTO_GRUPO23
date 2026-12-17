package ticketera.plataforma.resiliencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
import io.grpc.Status;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ticketera.plataforma.seguridad.RegistroCapturado;

/** ProteccionDeLlamadasTest verifica el circuito, el bulkhead, la traducción y los registros con operaciones simples */
class ProteccionDeLlamadasTest {

    private final ExecutorService hilos = Executors.newCachedThreadPool();
    private final AtomicInteger invocaciones = new AtomicInteger();
    private final List<ProteccionDeLlamadas> creadas = new CopyOnWriteArrayList<>();

    /** SinRespuestaDePrueba es la excepción que la fábrica de la prueba crea en lugar de la de un servicio */
    private static final class SinRespuestaDePrueba extends RuntimeException {
        private final String operacion;
        private final Status.Code codigo;

        /** SinRespuestaDePrueba recibe la operación, el código y la causa */
        SinRespuestaDePrueba(String operacion, Status.Code codigo, Throwable causa) {
            super("sin respuesta " + operacion + " " + codigo, causa);
            this.operacion = operacion;
            this.codigo = codigo;
        }
    }

    /** ResultadoDeNegocio es una excepción que la prueba declara como respuesta del servicio y no como falla */
    private static final class ResultadoDeNegocio extends RuntimeException {
    }

    /** cerrarTodo detiene los hilos de la prueba y cierra las protecciones para que no escriban en otra prueba */
    @AfterEach
    void cerrarTodo() {
        hilos.shutdownNow();
        creadas.forEach(ProteccionDeLlamadas::cerrar);
    }

    /** unaLlamadaQueRespondeDevuelveSuResultadoYDejaElCircuitoCerrado verifica el camino feliz */
    @Test
    void unaLlamadaQueRespondeDevuelveSuResultadoYDejaElCircuitoCerrado() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofSeconds(5), 2, 2);

        assertEquals("listo", proteccion.ejecutar("Operacion", () -> "listo"));

        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
        assertTrue(proteccion.disponible());
        assertEquals(0, proteccion.rechazosDelBulkhead());
    }

    /** lasFallasAbrenElCircuitoYLaLlamadaSiguienteNoLlegaALaOperacion verifica la traducción a UNAVAILABLE */
    @Test
    void lasFallasAbrenElCircuitoYLaLlamadaSiguienteNoLlegaALaOperacion() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 2);
        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("Operacion", this::fallar));
        }
        int antes = invocaciones.get();

        SinRespuestaDePrueba rechazada = assertThrows(SinRespuestaDePrueba.class,
                () -> proteccion.ejecutar("Operacion", this::fallar));

        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
        assertFalse(proteccion.disponible());
        assertEquals(Status.Code.UNAVAILABLE, rechazada.codigo);
        assertEquals("Operacion", rechazada.operacion);
        assertInstanceOf(CallNotPermittedException.class, rechazada.getCause());
        assertEquals(antes, invocaciones.get(), "el circuito abierto no llama a la operación");
    }

    /** lasLlamadasLentasAbrenElCircuitoAunqueResponden verifica el umbral de llamadas lentas */
    @Test
    void lasLlamadasLentasAbrenElCircuitoAunqueResponden() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofMillis(20), Duration.ofSeconds(30), 2, 2);

        for (int i = 0; i < 2; i++) {
            assertEquals("lenta", proteccion.ejecutar("Operacion", () -> {
                dormir(Duration.ofMillis(60));
                return "lenta";
            }));
        }

        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
    }

    /** unResultadoDeNegocioNoCuentaComoFallaNiSeRegistra verifica que el circuito no se abre por respuestas válidas */
    @Test
    void unResultadoDeNegocioNoCuentaComoFallaNiSeRegistra() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 2);

        try (RegistroCapturado registro = registro()) {
            for (int i = 0; i < 10; i++) {
                assertThrows(ResultadoDeNegocio.class, () -> proteccion.ejecutar("Operacion", () -> {
                    throw new ResultadoDeNegocio();
                }));
            }

            assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
            assertEquals(List.of(), registro.todos());
        }
    }

    /** elBulkheadLlenoRespondeSinEsperarSeCuentaYNoAbreElCircuito verifica RESOURCE_EXHAUSTED y el contador */
    @Test
    void elBulkheadLlenoRespondeSinEsperarSeCuentaYNoAbreElCircuito() throws Exception {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 1);
        CountDownLatch dentro = new CountDownLatch(1);
        CountDownLatch soltar = new CountDownLatch(1);
        Future<String> ocupada = hilos.submit(() -> proteccion.ejecutar("Operacion", () -> {
            dentro.countDown();
            esperar(soltar);
            return "terminada";
        }));
        assertTrue(dentro.await(5, TimeUnit.SECONDS));
        int antes = invocaciones.get();

        long inicio = System.nanoTime();
        SinRespuestaDePrueba rechazada = assertThrows(SinRespuestaDePrueba.class,
                () -> proteccion.ejecutar("Operacion", () -> "no debe correr"));
        Duration duracion = Duration.ofNanos(System.nanoTime() - inicio);
        for (int i = 0; i < 5; i++) {
            assertThrows(SinRespuestaDePrueba.class, () -> proteccion.ejecutar("Operacion", () -> "no debe correr"));
        }

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, rechazada.codigo);
        assertInstanceOf(BulkheadFullException.class, rechazada.getCause());
        assertTrue(duracion.compareTo(Duration.ofMillis(250)) < 0, "respondió en " + duracion);
        assertEquals(6, proteccion.rechazosDelBulkhead());
        assertEquals(antes, invocaciones.get());
        assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito(),
                "la saturación local no abre el circuito");
        soltar.countDown();
        assertEquals("terminada", ocupada.get(5, TimeUnit.SECONDS));
        assertEquals("otra", proteccion.ejecutar("Operacion", () -> "otra"));
    }

    /** unaLlamadaFallidaEscribeUnSoloWarnSinTrazaYLosRechazosNoEscribenNinguno verifica el WARN por llamada */
    @Test
    void unaLlamadaFallidaEscribeUnSoloWarnSinTrazaYLosRechazosNoEscribenNinguno() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 2);

        try (RegistroCapturado registro = registro()) {
            assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("CobrarOrden", this::fallar));

            List<ILoggingEvent> fallas = llamadasFallidas(registro);
            assertEquals(1, fallas.size());
            assertEquals(Level.WARN, fallas.getFirst().getLevel());
            assertEquals("pagos", valor(fallas.getFirst(), "servicio"));
            assertEquals("CobrarOrden", valor(fallas.getFirst(), "operacion"));
            assertEquals("UNAVAILABLE", valor(fallas.getFirst(), "codigo"));
            assertEquals("CLOSED", valor(fallas.getFirst(), "circuito"));
            assertNull(fallas.getFirst().getThrowableProxy(), "el registro no lleva traza");

            assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("CobrarOrden", this::fallar));
            assertEquals(2, llamadasFallidas(registro).size());
            assertEquals("OPEN", valor(llamadasFallidas(registro).getLast(), "circuito"),
                    "el estado se lee después de contar la falla");
            for (int i = 0; i < 5; i++) {
                assertThrows(SinRespuestaDePrueba.class, () -> proteccion.ejecutar("CobrarOrden", this::fallar));
            }
            assertEquals(2, llamadasFallidas(registro).size(), "los rechazos del circuito no escriben WARN");
        }
    }

    /** losCambiosDeEstadoSeRegistranYElCircuitoRecuperaSinNingunaLlamada verifica abierto, semiabierto y cerrado */
    @Test
    void losCambiosDeEstadoSeRegistranYElCircuitoRecuperaSinNingunaLlamada() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofMillis(200), 2, 2);

        try (RegistroCapturado registro = registro()) {
            for (int i = 0; i < 2; i++) {
                assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("Operacion", this::fallar));
            }
            esperar(() -> cambios(registro).size() >= 1);
            assertEquals(Level.WARN, cambios(registro).getFirst().getLevel());
            assertEquals("OPEN", valor(cambios(registro).getFirst(), "circuito"));

            esperar(() -> proteccion.estadoDelCircuito() == CircuitBreaker.State.HALF_OPEN);
            esperar(() -> cambios(registro).size() >= 2);
            assertTrue(proteccion.disponible(), "el semiabierto deja pasar las llamadas de prueba");
            assertEquals(Level.INFO, cambios(registro).get(1).getLevel());
            assertEquals("HALF_OPEN", valor(cambios(registro).get(1), "circuito"));

            for (int i = 0; i < 2; i++) {
                assertEquals("bien", proteccion.ejecutar("Operacion", () -> "bien"));
            }
            esperar(() -> cambios(registro).size() >= 3);
            assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
            assertEquals(Level.INFO, cambios(registro).get(2).getLevel());
            assertEquals("CLOSED", valor(cambios(registro).get(2), "circuito"));
        }
    }

    /** siElSemiabiertoFallaVuelveAAbrir verifica que las llamadas de prueba que fallan reabren el circuito */
    @Test
    void siElSemiabiertoFallaVuelveAAbrir() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofMillis(400), 2, 2);
        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("Operacion", this::fallar));
        }
        esperar(() -> proteccion.estadoDelCircuito() == CircuitBreaker.State.HALF_OPEN);

        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("Operacion", this::fallar));
        }

        assertEquals(CircuitBreaker.State.OPEN, proteccion.estadoDelCircuito());
    }

    /** cerrarCancelaLaTransicionPendienteYNoEscribeMasRegistros verifica el apagado con el circuito abierto */
    @Test
    void cerrarCancelaLaTransicionPendienteYNoEscribeMasRegistros() throws Exception {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofMillis(600), 2, 2);

        try (RegistroCapturado registro = registro()) {
            for (int i = 0; i < 2; i++) {
                assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("Operacion", this::fallar));
            }
            esperar(() -> cambios(registro).size() >= 1);
            int antes = registro.todos().size();

            proteccion.cerrar();
            Thread.sleep(1_000);

            assertEquals(CircuitBreaker.State.CLOSED, proteccion.estadoDelCircuito());
            assertEquals(antes, registro.todos().size(), "no hay registros después de cerrar");
        }
    }

    /** laExcepcionDeLaOperacionSeRelanzaSinCambios verifica que el decorador no oculta la falla original */
    @Test
    void laExcepcionDeLaOperacionSeRelanzaSinCambios() {
        ProteccionDeLlamadas proteccion = proteccion(4, 2, Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 2);
        IllegalStateException original = new IllegalStateException("original");

        IllegalStateException relanzada = assertThrows(IllegalStateException.class,
                () -> proteccion.ejecutar("Operacion", () -> {
                    throw original;
                }));

        assertSame(original, relanzada);
    }

    /** proteccion arma la protección de "pagos" con registros nuevos y valores cortos para las pruebas */
    private ProteccionDeLlamadas proteccion(int ventana, int minimo, Duration lenta, Duration abierto, int prueba,
            int concurrentes) {
        ParametrosDeResiliencia parametros = new ParametrosDeResiliencia(2, Duration.ofMillis(10), 2.0, 0.5, ventana,
                minimo, 50, 50, lenta, abierto, prueba, concurrentes, Duration.ZERO);
        ProteccionDeLlamadas proteccion = new ProteccionDeLlamadas("pagos", parametros,
                CircuitBreakerRegistry.ofDefaults(), BulkheadRegistry.ofDefaults(), ResultadoDeNegocio.class::isInstance,
                SinRespuestaDePrueba::new);
        creadas.add(proteccion);
        return proteccion;
    }

    /** fallar cuenta la invocación y falla como una llamada que el servicio no pudo atender */
    private String fallar() {
        invocaciones.incrementAndGet();
        throw new IllegalStateException("falló", Status.UNAVAILABLE.asRuntimeException());
    }

    /** registro captura lo que escribe ProteccionDeLlamadas */
    private static RegistroCapturado registro() {
        return new RegistroCapturado(ProteccionDeLlamadas.class.getName());
    }

    /** llamadasFallidas devuelve los registros de llamadas que fallaron, que son los que traen la operación */
    private static List<ILoggingEvent> llamadasFallidas(RegistroCapturado registro) {
        return registro.todos().stream().filter(evento -> tiene(evento, "operacion")).toList();
    }

    /** cambios devuelve los registros de cambios de estado del circuito */
    private static List<ILoggingEvent> cambios(RegistroCapturado registro) {
        return registro.todos().stream().filter(evento -> tiene(evento, "desde")).toList();
    }

    /** tiene indica si el registro trae el campo estructurado */
    private static boolean tiene(ILoggingEvent evento, String clave) {
        return evento.getKeyValuePairs() != null
                && evento.getKeyValuePairs().stream().anyMatch(par -> par.key.equals(clave));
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
}
