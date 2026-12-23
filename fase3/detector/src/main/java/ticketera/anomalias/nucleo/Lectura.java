package ticketera.anomalias.nucleo;

import java.util.Map;

/**
 * Resultado de observar un servicio.
 *
 * @param puntaje      puntaje del Random Cut Forest; NaN si no se pudo evaluar
 * @param contribucion cuánto del puntaje aporta cada señal; suman el puntaje
 */
public record Lectura(Estado estado, double puntaje, Map<Senal, Double> contribucion) {

    public enum Estado {
        /** Hay puntaje. */
        EVALUADA,
        /** Falta historial para puntuar: se está juntando la línea base o la ventana. */
        CALENTANDO,
        /** El servicio responde muy pocas llamadas para que su p95 o su proporción de errores signifiquen algo. */
        SIN_TRAFICO,
        /** Prometheus no tiene las series del servicio. */
        SIN_DATOS,
        /** No se pudo consultar Prometheus. */
        ERROR;

        public String etiqueta() {
            return name().toLowerCase();
        }
    }

    static Lectura sinPuntaje(Estado estado) {
        return new Lectura(estado, Double.NaN, Map.of());
    }
}
