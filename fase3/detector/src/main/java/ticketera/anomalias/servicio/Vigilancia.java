package ticketera.anomalias.servicio;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ticketera.anomalias.nucleo.Lectura;
import ticketera.anomalias.nucleo.Lectura.Estado;
import ticketera.anomalias.nucleo.Parametros;
import ticketera.anomalias.nucleo.Senal;
import ticketera.anomalias.nucleo.Senales;
import ticketera.anomalias.nucleo.Vigilante;
import ticketera.anomalias.prometheus.Consultas;
import ticketera.anomalias.prometheus.Prometheus;

/**
 * Cada pocos segundos lee las señales de cada servicio, las puntúa y publica el puntaje.
 *
 * <p>El servicio vigilado va en la etiqueta {@code objetivo} y no en {@code servicio}: esa la pone el ServiceMonitor con
 * el nombre del pod que expone la métrica, que aquí es el detector.
 */
@Component
public class Vigilancia implements HealthIndicator {

    private static final Logger REGISTRO = LoggerFactory.getLogger(Vigilancia.class);

    /** Estado publicado de un servicio. Lo escribe el planificador y lo leen los scrapes. */
    private static final class Objetivo {
        final Vigilante vigilante;
        volatile Lectura ultima = new Lectura(Estado.SIN_DATOS, Double.NaN, Map.of());
        boolean anomalo;

        Objetivo(Vigilante vigilante) {
            this.vigilante = vigilante;
        }
    }

    private final Prometheus prometheus;
    private final Consultas consultas;
    private final double traficoMinimo;
    private final MeterRegistry medidas;
    private final Clock reloj;
    private final Map<String, Objetivo> objetivos = new LinkedHashMap<>();
    private volatile double ultimaConsulta = Double.NaN;

    @Autowired
    public Vigilancia(Propiedades p, ModeloEnUso enUso, MeterRegistry medidas) {
        this(new Prometheus(p.prometheus(), p.plazo()), p, enUso, medidas, Clock.systemUTC());
    }

    Vigilancia(Prometheus prometheus, Propiedades p, ModeloEnUso enUso, MeterRegistry medidas, Clock reloj) {
        this.prometheus = prometheus;
        this.consultas = new Consultas(String.join("|", p.servicios()), p.ventana());
        this.traficoMinimo = p.traficoMinimo();
        this.medidas = medidas;
        this.reloj = reloj;
        for (String nombre : p.servicios()) {
            publicar(nombre);
            objetivos.put(nombre, new Objetivo(enUso.modelo().vigilantePara(nombre)));
        }
        Parametros parametros = enUso.modelo().parametros();
        Gauge.builder("ticketera_anomalia_modelo", () -> 1).description("Modelo en uso; el valor siempre es 1")
                .tags("version", enUso.version(), "origen", enUso.modelo().origen(), "arboles", "" + parametros.arboles(),
                        "muestra", "" + parametros.muestra(), "ventana", "" + parametros.ventana())
                .register(medidas);
        Gauge.builder("ticketera_anomalia_ultima_consulta_segundos", () -> ultimaConsulta)
                .description("Hora Unix de la última consulta correcta a Prometheus").register(medidas);
    }

    private void publicar(String nombre) {
        Tags etiquetas = Tags.of("objetivo", nombre);
        Gauge.builder("ticketera_anomalia_puntaje", () -> objetivos.get(nombre).ultima.puntaje())
                .description("Puntaje del Random Cut Forest; NaN mientras no se puede evaluar").tags(etiquetas).register(medidas);
        Gauge.builder("ticketera_anomalia_umbral", () -> objetivos.get(nombre).vigilante.umbral())
                .description("Puntaje a partir del cual la lectura es anómala").tags(etiquetas).register(medidas);
        for (Senal senal : Senal.values()) {
            Gauge.builder("ticketera_anomalia_contribucion",
                            () -> objetivos.get(nombre).ultima.contribucion().getOrDefault(senal, Double.NaN))
                    .description("Parte del puntaje que aporta cada señal").tags(etiquetas.and("senal", senal.etiqueta()))
                    .register(medidas);
        }
        for (Estado estado : Estado.values()) {
            contar(nombre, estado, 0);
        }
    }

    @Scheduled(fixedRateString = "${detector.intervalo}")
    public void revisar() {
        Map<String, Double> trafico;
        Map<String, Double> errores;
        Map<String, Double> latencia;
        try {
            trafico = prometheus.instante(consultas.trafico());
            errores = prometheus.instante(consultas.errores());
            latencia = prometheus.instante(consultas.latencia());
        } catch (Prometheus.NoDisponible e) {
            REGISTRO.warn("No hay puntaje: {}", e.getMessage());
            objetivos.forEach((nombre, o) -> anotar(nombre, o, o.vigilante.sinLectura(Estado.ERROR)));
            return;
        }
        ultimaConsulta = reloj.millis() / 1000.0;
        objetivos.forEach((nombre, o) -> {
            Double porSegundo = trafico.get(nombre);
            Lectura lectura;
            if (porSegundo == null) {
                lectura = o.vigilante.sinLectura(Estado.SIN_DATOS);
            } else if (porSegundo < traficoMinimo || !errores.containsKey(nombre) || !latencia.containsKey(nombre)) {
                lectura = o.vigilante.sinLectura(Estado.SIN_TRAFICO);
            } else {
                // La resta de dos tasas puede dar -1e-17 o 1.0000000002
                double proporcion = Math.clamp(errores.get(nombre), 0, 1);
                lectura = o.vigilante.observar(new Senales(latencia.get(nombre), proporcion, porSegundo));
            }
            anotar(nombre, o, lectura);
        });
    }

    private void anotar(String nombre, Objetivo o, Lectura lectura) {
        o.ultima = lectura;
        contar(nombre, lectura.estado(), 1);
        boolean anomalo = lectura.puntaje() > o.vigilante.umbral();
        if (anomalo != o.anomalo) {
            REGISTRO.atInfo().addKeyValue("objetivo", nombre).addKeyValue("puntaje", lectura.puntaje())
                    .addKeyValue("umbral", o.vigilante.umbral()).addKeyValue("contribucion", lectura.contribucion())
                    .log(anomalo ? "El puntaje pasó el umbral" : "El puntaje volvió a lo normal");
        }
        o.anomalo = anomalo;
    }

    private void contar(String nombre, Estado estado, int cuantas) {
        medidas.counter("ticketera_anomalia_lecturas", "objetivo", nombre, "resultado", estado.etiqueta()).increment(cuantas);
    }

    /** Detalle para diagnosticar. No decide liveness ni readiness: reiniciar el detector no arregla Prometheus. */
    @Override
    public Health health() {
        Map<String, String> estados = new LinkedHashMap<>();
        objetivos.forEach((nombre, o) -> estados.put(nombre, o.ultima.estado().etiqueta()));
        boolean consultando = objetivos.values().stream().noneMatch(o -> o.ultima.estado() == Estado.ERROR);
        return (consultando ? Health.up() : Health.down()).withDetails(estados).build();
    }
}
