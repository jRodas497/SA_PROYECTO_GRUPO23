package ticketera.anomalias.calibracion;

import java.util.List;
import java.util.Map;
import ticketera.anomalias.nucleo.Senales;

/**
 * Datos de una calibración: el plan (qué pasó y cuándo) y lo que Prometheus midió.
 *
 * @param origen        entorno donde se midió: «local», «produccion»
 * @param paso          segundos entre lecturas; el mismo intervalo del detector
 * @param sloSegundos   límite de latencia del SLO, como aparece en la etiqueta {@code le} del histograma
 * @param sloObjetivo   proporción de llamadas buenas que promete el SLO
 * @param entrenamiento tramo normal con el que se construye el bosque
 * @param validacion    tramo normal aparte, para fijar el umbral
 * @param episodios     fallas inyectadas y controles
 * @param lecturas      por servicio; vacío en el plan, antes de capturar
 */
public record Datos(String origen, String descripcion, int paso, String sloSegundos, double sloObjetivo, Tramo entrenamiento,
        Tramo validacion, List<Episodio> episodios, Map<String, List<Fila>> lecturas) {

    /** Segundos Unix, con los dos extremos incluidos. */
    public record Tramo(long inicio, long fin) {
        boolean contiene(long t) {
            return t >= inicio && t <= fin;
        }
    }

    /**
     * @param conjunto «calibracion» sirve para elegir los parámetros; «prueba» se reserva y solo se mide al final
     * @param falla    false en un control, como un despliegue sin falla: ahí cualquier alarma es falsa
     */
    public record Episodio(String nombre, String objetivo, String conjunto, boolean falla, long inicio, long fin) {
    }

    /** Lo medido en un segundo. Un valor null es que Prometheus no lo tenía. */
    public record Fila(long t, Double latencia, Double errores, Double trafico, Double lentas) {

        /** Las señales, o null si no se puntuaría esta lectura. */
        Senales senales(double traficoMinimo) {
            return latencia == null || errores == null || trafico == null || trafico < traficoMinimo ? null
                    : new Senales(latencia, Math.clamp(errores, 0, 1), trafico);
        }

        /** Proporción de llamadas que gastan presupuesto de error: fallaron o tardaron más que el límite. */
        double malas() {
            return Math.min(1, Math.max(0, errores == null ? 0 : errores) + Math.max(0, lentas == null ? 0 : lentas));
        }
    }
}
