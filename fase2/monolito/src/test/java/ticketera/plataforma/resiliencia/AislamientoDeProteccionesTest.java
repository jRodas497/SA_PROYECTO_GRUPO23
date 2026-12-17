package ticketera.plataforma.resiliencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * AislamientoDeProteccionesTest verifica que las protecciones de Pagos e Inventario, creadas sobre los mismos
 * registros, no se afectan entre sí: cada servicio tiene su propio circuito y su propio bulkhead
 */
class AislamientoDeProteccionesTest {

    private final ExecutorService hilos = Executors.newCachedThreadPool();
    private final CircuitBreakerRegistry circuitos = CircuitBreakerRegistry.ofDefaults();
    private final BulkheadRegistry bulkheads = BulkheadRegistry.ofDefaults();
    private final RetryRegistry reintentos = RetryRegistry.ofDefaults();

    private ProteccionDeLlamadas pagos;
    private ProteccionDeLlamadas inventario;

    /** crear arma las dos protecciones sobre los mismos registros, con un circuito que abre con dos fallas */
    @BeforeEach
    void crear() {
        ParametrosDeResiliencia parametros = new ParametrosDeResiliencia(1, Duration.ofMillis(10), 2.0, 0.5, 4, 2, 50,
                50, Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 1, Duration.ZERO);
        pagos = new ProteccionDeLlamadas("pagos", parametros, circuitos, bulkheads, reintentos, falla -> false,
                falla -> false, (operacion, codigo, causa) -> new IllegalStateException("pagos " + codigo, causa));
        inventario = new ProteccionDeLlamadas("inventario", parametros, circuitos, bulkheads, reintentos,
                falla -> false, falla -> false,
                (operacion, codigo, causa) -> new IllegalStateException("inventario " + codigo, causa));
    }

    /** cerrar detiene los hilos y cierra las dos protecciones */
    @AfterEach
    void cerrar() {
        hilos.shutdownNow();
        pagos.cerrar();
        inventario.cerrar();
    }

    /** losRegistrosGuardanUnCircuitoYUnBulkheadPorServicio verifica los nombres con que se registran */
    @Test
    void losRegistrosGuardanUnCircuitoYUnBulkheadPorServicio() {
        assertTrue(circuitos.find("pagos").isPresent());
        assertTrue(circuitos.find("inventario").isPresent());
        assertTrue(bulkheads.find("pagos").isPresent());
        assertTrue(bulkheads.find("inventario").isPresent());
        assertEquals(2, circuitos.getAllCircuitBreakers().size());
        assertEquals(2, bulkheads.getAllBulkheads().size());
    }

    /** abrirElCircuitoDePagosNoAfectaAInventario verifica el aislamiento en un sentido */
    @Test
    void abrirElCircuitoDePagosNoAfectaAInventario() {
        abrir(pagos);

        assertEquals(CircuitBreaker.State.OPEN, pagos.estadoDelCircuito());
        assertFalse(pagos.disponible());
        assertEquals(CircuitBreaker.State.CLOSED, inventario.estadoDelCircuito());
        assertTrue(inventario.disponible());
        assertEquals("bien", inventario.ejecutar("Operacion", () -> "bien"));
        assertEquals(CircuitBreaker.State.CLOSED, circuitos.find("inventario").orElseThrow().getState());
    }

    /** abrirElCircuitoDeInventarioNoAfectaAPagos verifica el aislamiento en el otro sentido */
    @Test
    void abrirElCircuitoDeInventarioNoAfectaAPagos() {
        abrir(inventario);

        assertEquals(CircuitBreaker.State.OPEN, inventario.estadoDelCircuito());
        assertFalse(inventario.disponible());
        assertEquals(CircuitBreaker.State.CLOSED, pagos.estadoDelCircuito());
        assertTrue(pagos.disponible());
        assertEquals("bien", pagos.ejecutar("Operacion", () -> "bien"));
        assertEquals(CircuitBreaker.State.CLOSED, circuitos.find("pagos").orElseThrow().getState());
    }

    /** unBulkheadLlenoDeUnServicioNoOcupaElDelOtro verifica que cada servicio tiene su propio cupo */
    @Test
    void unBulkheadLlenoDeUnServicioNoOcupaElDelOtro() throws Exception {
        CountDownLatch dentro = new CountDownLatch(1);
        CountDownLatch soltar = new CountDownLatch(1);
        Future<String> ocupada = hilos.submit(() -> pagos.ejecutar("Operacion", () -> {
            dentro.countDown();
            esperar(soltar);
            return "terminada";
        }));
        assertTrue(dentro.await(5, TimeUnit.SECONDS));

        assertThrows(IllegalStateException.class, () -> pagos.ejecutar("Operacion", () -> "no debe correr"));
        assertEquals("bien", inventario.ejecutar("Operacion", () -> "bien"));

        assertEquals(1, pagos.rechazosDelBulkhead());
        assertEquals(0, inventario.rechazosDelBulkhead());
        assertNotNull(bulkheads.find("inventario").orElseThrow());
        soltar.countDown();
        assertEquals("terminada", ocupada.get(5, TimeUnit.SECONDS));
    }

    /** abrir provoca dos fallas seguidas, que bastan para abrir el circuito de la prueba */
    private static void abrir(ProteccionDeLlamadas proteccion) {
        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalArgumentException.class, () -> proteccion.ejecutar("Operacion", () -> {
                throw new IllegalArgumentException("falló");
            }));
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
}
