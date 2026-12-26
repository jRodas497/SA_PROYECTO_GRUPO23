package ticketera.anomalias.nucleo;

import com.amazon.randomcutforest.RandomCutForest;
import com.amazon.randomcutforest.config.Precision;
import com.amazon.randomcutforest.returntypes.DiVector;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Puntúa las lecturas de un servicio con su propio Random Cut Forest. No es seguro entre hilos.
 *
 * <p>Cada punto del bosque son las últimas {@code ventana} lecturas normalizadas. El puntaje mide cuánto cambiaría el
 * bosque al insertar el punto: uno parecido a los conocidos queda hondo en los árboles y puntúa cerca de 1; uno aislado se
 * separa en los primeros cortes y puntúa más.
 */
public final class Vigilante {

    private static final int SENALES = Senal.values().length;

    private final Parametros parametros;
    private final double umbral;
    private final Deque<double[]> ventana = new ArrayDeque<>();
    /** Lecturas del calentamiento; null cuando ya hay bosque. */
    private List<Senales> historial;
    private Normalizacion normalizacion;
    private RandomCutForest bosque;
    private int anomalasSeguidas;

    /** Sin línea base: junta {@code calentamiento} lecturas antes de dar el primer puntaje. */
    public Vigilante(Parametros parametros, double umbral) {
        this.parametros = parametros;
        this.umbral = umbral;
        this.historial = new ArrayList<>();
    }

    /** Con línea base: puede puntuar en cuanto se llena la primera ventana. */
    public Vigilante(Parametros parametros, LineaBase base) {
        this(parametros, base.umbral());
        entrenar(base.lecturas());
    }

    public double umbral() {
        return umbral;
    }

    /** Puntúa la lectura y después la aprende, salvo que sea anómala. */
    public Lectura observar(Senales senales) {
        if (bosque == null) {
            historial.add(senales);
            if (historial.size() >= parametros.calentamiento()) {
                entrenar(historial);
            }
            return Lectura.sinPuntaje(Lectura.Estado.CALENTANDO);
        }
        double[] punto = agregar(senales);
        if (punto == null) {
            return Lectura.sinPuntaje(Lectura.Estado.CALENTANDO);
        }
        double puntaje = bosque.getAnomalyScore(punto);
        Lectura lectura = new Lectura(Lectura.Estado.EVALUADA, puntaje, contribucion(punto));
        // Si aprendiera un incidente, dejaría de verlo mientras todavía ocurre. Pero un cambio que dura más que el límite
        // ya no es un incidente: sin este tope, la alerta quedaría encendida para siempre
        anomalasSeguidas = puntaje > umbral ? anomalasSeguidas + 1 : 0;
        if (anomalasSeguidas == 0 || anomalasSeguidas > parametros.limiteSinAprender()) {
            bosque.update(punto);
        }
        return lectura;
    }

    /** Un hueco: las lecturas de antes y de después no son consecutivas, así que la ventana empieza de nuevo. */
    public Lectura sinLectura(Lectura.Estado motivo) {
        ventana.clear();
        return Lectura.sinPuntaje(motivo);
    }

    private void entrenar(List<Senales> lecturas) {
        List<Senales> validas = lecturas.stream().filter(Objects::nonNull).toList();
        if (validas.size() < parametros.muestra() + parametros.ventana()) {
            throw new IllegalArgumentException("La línea base tiene %d lecturas y la muestra es de %d"
                    .formatted(validas.size(), parametros.muestra()));
        }
        normalizacion = Normalizacion.de(validas);
        bosque = RandomCutForest.builder()
                .dimensions(SENALES * parametros.ventana())
                .shingleSize(parametros.ventana())
                .numberOfTrees(parametros.arboles())
                .sampleSize(parametros.muestra())
                .randomSeed(parametros.semilla())
                .precision(Precision.FLOAT_32)
                .parallelExecutionEnabled(false)
                .build();
        ventana.clear();
        for (Senales s : lecturas) {
            double[] punto = s == null ? null : agregar(s);
            if (s == null) {
                ventana.clear();
            } else if (punto != null) {
                bosque.update(punto);
            }
        }
        ventana.clear();
        historial = null;
    }

    /** Agrega la lectura a la ventana y devuelve el punto del bosque, o null si la ventana todavía no está llena. */
    private double[] agregar(Senales senales) {
        ventana.addLast(normalizacion.aplicar(senales));
        if (ventana.size() < parametros.ventana()) {
            return null;
        }
        double[] punto = new double[SENALES * parametros.ventana()];
        int i = 0;
        for (double[] lectura : ventana) {
            System.arraycopy(lectura, 0, punto, i, SENALES);
            i += SENALES;
        }
        ventana.removeFirst();
        return punto;
    }

    private Map<Senal, Double> contribucion(double[] punto) {
        DiVector atribucion = bosque.getAnomalyAttribution(punto);
        Map<Senal, Double> porSenal = new EnumMap<>(Senal.class);
        for (int i = 0; i < punto.length; i++) {
            porSenal.merge(Senal.values()[i % SENALES], atribucion.getHighLowSum(i), Double::sum);
        }
        return porSenal;
    }
}
