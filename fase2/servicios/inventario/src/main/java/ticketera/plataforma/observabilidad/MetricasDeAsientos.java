package ticketera.plataforma.observabilidad;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import ticketera.inventario.aplicacion.puertos.ConteoDeAsientos;
import ticketera.inventario.aplicacion.puertos.ConteoDeAsientos.ConteoPorEvento;

/**
 * MetricasDeAsientos publica por evento los asientos disponibles y los reservados con reserva vigente, leídos
 * con una sola consulta que se guarda durante la vigencia indicada; si la base falla conserva los últimos valores
 * y solo lo registra en DEBUG, y deja en 0 la serie de un evento ya visto que deja de tener asientos por vender o expirar
 */
public class MetricasDeAsientos {
    public static final String DISPONIBLES = "ticketera.asientos.disponibles";
    public static final String RESERVADOS = "ticketera.asientos.reservados";
    public static final String ETIQUETA = "evento_id";
    public static final Duration VIGENCIA_MINIMA = Duration.ofSeconds(1);
    public static final Duration VIGENCIA_MAXIMA = Duration.ofMinutes(5);
    private static final Logger LOG = LoggerFactory.getLogger(MetricasDeAsientos.class);

    /** Serie guarda los dos valores de un evento */
    private static final class Serie {
        volatile long disponibles;
        volatile long reservados;
    }

    private final ConteoDeAsientos conteo;
    private final MeterRegistry registro;
    private final Clock reloj;
    private final Duration vigencia;
    private final Map<String, Serie> series = new ConcurrentHashMap<>();
    private Instant ultimoIntento;

    /** MetricasDeAsientos recibe la lectura, el registro, el reloj y la vigencia, que debe estar entre 1 s y 5 min */
    public MetricasDeAsientos(ConteoDeAsientos conteo, MeterRegistry registro, Clock reloj, Duration vigencia) {
        if (vigencia == null || vigencia.compareTo(VIGENCIA_MINIMA) < 0 || vigencia.compareTo(VIGENCIA_MAXIMA) > 0) {
            throw new IllegalArgumentException("La vigencia de las métricas de asientos debe estar entre "
                    + VIGENCIA_MINIMA + " y " + VIGENCIA_MAXIMA + " y es " + vigencia);
        }
        this.conteo = conteo;
        this.registro = registro;
        this.reloj = reloj;
        this.vigencia = vigencia;
    }

    /** sincronizar renueva la lectura si venció, para que las series aparezcan y desaparezcan sin esperar un scrape */
    @Scheduled(fixedDelayString = "${ticketera.inventario.metricas.asientos.vigencia:PT5S}")
    public void sincronizar() {
        refrescarSiVencida();
    }

    /** refrescarSiVencida lee la base una sola vez por vigencia, aunque lleguen varias lecturas a la vez */
    private synchronized void refrescarSiVencida() {
        Instant ahora = reloj.instant();
        if (ultimoIntento != null && Duration.between(ultimoIntento, ahora).compareTo(vigencia) < 0) {
            return;
        }
        ultimoIntento = ahora;
        Map<String, ConteoPorEvento> lectura;
        try {
            lectura = conteo.porEvento(ahora);
        } catch (RuntimeException falla) {
            LOG.debug("No se pudo leer el conteo de asientos, se conservan los últimos valores: {}",
                    falla.getClass().getName());
            return;
        }
        aplicar(lectura);
    }

    /** aplicar actualiza los valores, crea las series de los eventos nuevos y deja en 0 las de los que ya no están */
    private void aplicar(Map<String, ConteoPorEvento> lectura) {
        series.forEach((eventoId, serie) -> {
            if (!lectura.containsKey(eventoId)) {
                serie.disponibles = 0;
                serie.reservados = 0;
            }
        });
        lectura.forEach((eventoId, valores) -> {
            Serie serie = series.computeIfAbsent(eventoId, this::crear);
            serie.disponibles = valores.disponibles();
            serie.reservados = valores.reservados();
        });
    }

    /** crear registra las dos series de un evento, con la serie como referencia fuerte */
    private Serie crear(String eventoId) {
        Serie serie = new Serie();
        Gauge.builder(DISPONIBLES, serie, s -> leer(s, true))
                .description("Asientos DISPONIBLE del evento")
                .tag(ETIQUETA, eventoId).strongReference(true).register(registro);
        Gauge.builder(RESERVADOS, serie, s -> leer(s, false))
                .description("Asientos del evento con una reserva vigente")
                .tag(ETIQUETA, eventoId).strongReference(true).register(registro);
        return serie;
    }

    /** leer renueva la lectura si venció y devuelve el valor guardado de la serie */
    private double leer(Serie serie, boolean disponibles) {
        refrescarSiVencida();
        return disponibles ? serie.disponibles : serie.reservados;
    }
}
