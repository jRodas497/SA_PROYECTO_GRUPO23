package ticketera.plataforma.resiliencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** MetricasDeProteccionesTest verifica el contador de rechazos del bulkhead con ninguna, una y dos protecciones */
class MetricasDeProteccionesTest {

    private final ExecutorService hilos = Executors.newCachedThreadPool();
    private final List<ProteccionDeLlamadas> creadas = new ArrayList<>();
    private final SimpleMeterRegistry registro = new SimpleMeterRegistry();

    /** cerrar detiene los hilos y cierra las protecciones */
    @AfterEach
    void cerrar() {
        hilos.shutdownNow();
        creadas.forEach(ProteccionDeLlamadas::cerrar);
    }

    /** sinProteccionesNoPublicaNadaYNoFalla verifica el caso de los dos destinos en proceso */
    @Test
    void sinProteccionesNoPublicaNadaYNoFalla() {
        new MetricasDeProtecciones(List::of).bindTo(registro);

        assertEquals(List.of(), registro.getMeters());
    }

    /** conUnaProteccionPublicaUnContadorEnCeroQueSigueSusRechazos verifica una protección con su etiqueta */
    @Test
    void conUnaProteccionPublicaUnContadorEnCeroQueSigueSusRechazos() throws Exception {
        ProteccionDeLlamadas pagos = proteccion("pagos");
        new MetricasDeProtecciones(() -> List.of(pagos)).bindTo(registro);

        assertEquals(1, registro.getMeters().size());
        assertEquals(0.0, rechazos("pagos"));
        rechazar(pagos);
        assertEquals(1.0, rechazos("pagos"));
        assertEquals(pagos.rechazosDelBulkhead(), (long) rechazos("pagos"));
    }

    /** conDosProteccionesCadaContadorSigueLaSuya verifica que no se mezclan y que la única etiqueta es el nombre */
    @Test
    void conDosProteccionesCadaContadorSigueLaSuya() throws Exception {
        ProteccionDeLlamadas pagos = proteccion("pagos");
        ProteccionDeLlamadas inventario = proteccion("inventario");
        new MetricasDeProtecciones(() -> List.of(pagos, inventario)).bindTo(registro);

        rechazar(inventario);
        rechazar(inventario);
        rechazar(pagos);

        assertEquals(2, registro.getMeters().size());
        assertEquals(1.0, rechazos("pagos"));
        assertEquals(2.0, rechazos("inventario"));
        registro.getMeters().forEach(medidor -> {
            assertEquals(MetricasDeProtecciones.RECHAZOS, medidor.getId().getName());
            assertEquals(1, medidor.getId().getTags().size());
            assertEquals("name", medidor.getId().getTags().getFirst().getKey());
        });
    }

    /** rechazos lee el valor del contador de un servicio */
    private double rechazos(String servicio) {
        return registro.get(MetricasDeProtecciones.RECHAZOS).tag("name", servicio).functionCounter().count();
    }

    /** proteccion crea una protección de un solo cupo, que se llena con una llamada en curso */
    private ProteccionDeLlamadas proteccion(String servicio) {
        ParametrosDeResiliencia parametros = new ParametrosDeResiliencia(1, Duration.ofMillis(10), 2.0, 0.5, 10, 10,
                50, 50, Duration.ofSeconds(5), Duration.ofSeconds(30), 2, 1, Duration.ZERO);
        ProteccionDeLlamadas proteccion = new ProteccionDeLlamadas(servicio, parametros,
                CircuitBreakerRegistry.ofDefaults(), BulkheadRegistry.ofDefaults(), RetryRegistry.ofDefaults(),
                falla -> false, falla -> false,
                (operacion, codigo, causa) -> new IllegalStateException(operacion + " " + codigo, causa));
        creadas.add(proteccion);
        return proteccion;
    }

    /** rechazar ocupa el único cupo con una llamada y logra que otra sea rechazada por el bulkhead lleno */
    private void rechazar(ProteccionDeLlamadas proteccion) throws Exception {
        CountDownLatch dentro = new CountDownLatch(1);
        CountDownLatch soltar = new CountDownLatch(1);
        Future<String> ocupada = hilos.submit(() -> proteccion.ejecutar("Operacion", () -> {
            dentro.countDown();
            esperar(soltar);
            return "terminada";
        }));
        assertTrue(dentro.await(5, TimeUnit.SECONDS));

        assertThrows(IllegalStateException.class, () -> proteccion.ejecutar("Operacion", () -> "no debe correr"));

        soltar.countDown();
        assertEquals("terminada", ocupada.get(5, TimeUnit.SECONDS));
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
