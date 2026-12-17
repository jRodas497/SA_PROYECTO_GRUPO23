package ticketera.plataforma.observabilidad;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.RelojControlable;
import ticketera.inventario.aplicacion.puertos.ConteoDeAsientos;
import ticketera.inventario.aplicacion.puertos.ConteoDeAsientos.ConteoPorEvento;
import ticketera.plataforma.seguridad.RegistroCapturado;

/** MetricasDeAsientosTest comprueba la caché, las series y la falla de la base con un conteo falso y reloj manual */
class MetricasDeAsientosTest {

    private static final Duration VIGENCIA = Duration.ofSeconds(5);

    private final MeterRegistry registro = new SimpleMeterRegistry();
    private final RelojControlable reloj = new RelojControlable(Instant.parse("2027-01-15T18:00:00Z"));
    private final AtomicInteger lecturas = new AtomicInteger();
    private final Map<String, ConteoPorEvento> datos = new LinkedHashMap<>();
    private volatile boolean fallar;
    private volatile long demoraMs;
    private MetricasDeAsientos metricas;

    /** crear arma las métricas con un conteo que cuenta sus lecturas y puede fallar o tardar */
    @BeforeEach
    void crear() {
        metricas = new MetricasDeAsientos(ahora -> {
            lecturas.incrementAndGet();
            if (demoraMs > 0) {
                dormir(demoraMs);
            }
            if (fallar) {
                throw new IllegalStateException("base caída con datos de conexión");
            }
            return new LinkedHashMap<>(datos);
        }, registro, reloj, VIGENCIA);
    }

    /** lasSeriesSeCreanConLosValoresDeLaLectura verifica el alta de las dos series de cada evento */
    @Test
    void lasSeriesSeCreanConLosValoresDeLaLectura() {
        datos.put("e1", new ConteoPorEvento(7, 2));
        datos.put("e2", new ConteoPorEvento(0, 4));

        metricas.sincronizar();

        assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e1")).isEqualTo(7.0);
        assertThat(valor(MetricasDeAsientos.RESERVADOS, "e1")).isEqualTo(2.0);
        assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e2")).isEqualTo(0.0);
        assertThat(valor(MetricasDeAsientos.RESERVADOS, "e2")).isEqualTo(4.0);
        assertThat(registro.getMeters()).hasSize(4);
    }

    /** sinEventosNoSeRegistraNada verifica que sin lectura con asientos no hay series */
    @Test
    void sinEventosNoSeRegistraNada() {
        metricas.sincronizar();

        assertThat(registro.getMeters()).isEmpty();
    }

    /** laCachéLeeUnaVezPorVigenciaAunqueSePidanMuchasSeries verifica el límite de la vigencia con el reloj manual */
    @Test
    void laCachéLeeUnaVezPorVigenciaAunqueSePidanMuchasSeries() {
        datos.put("e1", new ConteoPorEvento(1, 1));
        datos.put("e2", new ConteoPorEvento(2, 2));
        metricas.sincronizar();
        assertThat(lecturas).hasValue(1);

        leerTodas();
        leerTodas();
        reloj.avanzar(VIGENCIA.minusMillis(1));
        leerTodas();
        assertThat(lecturas).hasValue(1);

        datos.put("e1", new ConteoPorEvento(9, 9));
        reloj.avanzar(Duration.ofMillis(1));
        leerTodas();
        leerTodas();

        assertThat(lecturas).hasValue(2);
        assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e1")).isEqualTo(9.0);
    }

    /** lasLecturasConcurrentesHacenUnaSolaConsulta verifica ocho hilos que piden series a la vez con una base lenta */
    @Test
    void lasLecturasConcurrentesHacenUnaSolaConsulta() throws Exception {
        datos.put("e1", new ConteoPorEvento(3, 1));
        metricas.sincronizar();
        reloj.avanzar(VIGENCIA);
        lecturas.set(0);
        demoraMs = 200;
        CountDownLatch salida = new CountDownLatch(1);
        ExecutorService hilos = Executors.newFixedThreadPool(8);
        try {
            List<Future<Double>> valores = new ArrayList<>();
            for (int hilo = 0; hilo < 8; hilo++) {
                valores.add(hilos.submit(() -> {
                    salida.await();
                    return valor(MetricasDeAsientos.DISPONIBLES, "e1");
                }));
            }
            salida.countDown();
            for (Future<Double> valor : valores) {
                assertThat(valor.get(10, TimeUnit.SECONDS)).isEqualTo(3.0);
            }
        } finally {
            hilos.shutdownNow();
        }

        assertThat(lecturas).hasValue(1);
    }

    /** unEventoQueDesapareceQuedaEnCeroYSigueRegistrado verifica que no se da de baja y que puede volver */
    @Test
    void unEventoQueDesapareceQuedaEnCeroYSigueRegistrado() {
        datos.put("e1", new ConteoPorEvento(5, 3));
        datos.put("e2", new ConteoPorEvento(1, 1));
        metricas.sincronizar();

        datos.remove("e1");
        reloj.avanzar(VIGENCIA);
        metricas.sincronizar();

        assertThat(registro.getMeters()).hasSize(4);
        assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e1")).isEqualTo(0.0);
        assertThat(valor(MetricasDeAsientos.RESERVADOS, "e1")).isEqualTo(0.0);
        assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e2")).isEqualTo(1.0);

        datos.put("e1", new ConteoPorEvento(2, 0));
        reloj.avanzar(VIGENCIA);
        metricas.sincronizar();

        assertThat(registro.getMeters()).hasSize(4);
        assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e1")).isEqualTo(2.0);
    }

    /** unaFallaConservaLosValoresNoReintentaAntesDeLaVigenciaYRegistraUnaLineaDebug verifica los tres efectos */
    @Test
    void unaFallaConservaLosValoresNoReintentaAntesDeLaVigenciaYRegistraUnaLineaDebug() {
        datos.put("e1", new ConteoPorEvento(5, 3));
        metricas.sincronizar();
        fallar = true;
        reloj.avanzar(VIGENCIA);
        lecturas.set(0);

        try (RegistroCapturado registroDeLog = new RegistroCapturado(MetricasDeAsientos.class.getName())) {
            leerTodas();
            leerTodas();
            metricas.sincronizar();
            reloj.avanzar(VIGENCIA.minusMillis(1));
            leerTodas();

            assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e1")).isEqualTo(5.0);
            assertThat(valor(MetricasDeAsientos.RESERVADOS, "e1")).isEqualTo(3.0);
            assertThat(lecturas).hasValue(1);
            assertThat(registroDeLog.todos()).hasSize(1);
            ILoggingEvent linea = registroDeLog.todos().getFirst();
            assertThat(linea.getLevel()).isEqualTo(Level.DEBUG);
            assertThat(linea.getThrowableProxy()).isNull();
            assertThat(linea.getFormattedMessage()).doesNotContain("\n").doesNotContain("datos de conexión");

            reloj.avanzar(Duration.ofMillis(1));
            leerTodas();
            assertThat(lecturas).hasValue(2);
            assertThat(registroDeLog.todos()).hasSize(2);
        }
    }

    /** despuésDeUnaFallaLaBaseRecuperadaActualizaLosValores verifica que la lectura siguiente vuelve a funcionar */
    @Test
    void despuésDeUnaFallaLaBaseRecuperadaActualizaLosValores() {
        datos.put("e1", new ConteoPorEvento(5, 3));
        metricas.sincronizar();
        fallar = true;
        reloj.avanzar(VIGENCIA);
        metricas.sincronizar();
        fallar = false;
        datos.put("e1", new ConteoPorEvento(4, 4));
        reloj.avanzar(VIGENCIA);

        assertThat(valor(MetricasDeAsientos.DISPONIBLES, "e1")).isEqualTo(4.0);
        assertThat(valor(MetricasDeAsientos.RESERVADOS, "e1")).isEqualTo(4.0);
    }

    /** unaVigenciaFueraDeRangoONulaFallaAlCrear verifica los límites de uno y cinco minutos */
    @Test
    void unaVigenciaFueraDeRangoONulaFallaAlCrear() {
        ConteoDeAsientos vacio = ahora -> Map.of();
        for (Duration invalida : new Duration[] {null, Duration.ZERO, Duration.ofMillis(999),
                Duration.ofMinutes(5).plusMillis(1), Duration.ofSeconds(-5)}) {
            assertThatThrownBy(() -> new MetricasDeAsientos(vacio, registro, reloj, invalida))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("vigencia");
        }
        new MetricasDeAsientos(vacio, registro, reloj, Duration.ofSeconds(1));
        new MetricasDeAsientos(vacio, registro, reloj, Duration.ofMinutes(5));
    }

    /** valor lee el valor actual de una serie por su nombre y su evento */
    private double valor(String nombre, String evento) {
        return registro.get(nombre).tag(MetricasDeAsientos.ETIQUETA, evento).gauge().value();
    }

    /** leerTodas lee las dos series de cada evento registrado, como hace un scrape */
    private void leerTodas() {
        registro.getMeters().forEach(medidor -> {
            if (medidor instanceof Gauge gauge) {
                gauge.value();
            }
        });
    }

    /** dormir espera sin lanzar la interrupción como excepción comprobada */
    private static void dormir(long milisegundos) {
        try {
            Thread.sleep(milisegundos);
        } catch (InterruptedException interrupcion) {
            Thread.currentThread().interrupt();
        }
    }
}
