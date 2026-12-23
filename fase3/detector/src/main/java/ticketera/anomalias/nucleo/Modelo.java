package ticketera.anomalias.nucleo;

import java.util.Map;

/**
 * El artefacto que registra la calibración y carga el detector.
 *
 * @param origen           de dónde salieron los datos: «local» no es evidencia de producción
 * @param umbralPorDefecto para los servicios que no tienen línea base
 * @param lineasBase       por servicio
 */
public record Modelo(String origen, String creado, Parametros parametros, double umbralPorDefecto,
        Map<String, LineaBase> lineasBase) {

    /** Vigilante para un servicio: con su línea base si la tiene, o uno que primero la aprende. */
    public Vigilante vigilantePara(String servicio) {
        LineaBase base = lineasBase.get(servicio);
        return base == null ? new Vigilante(parametros, umbralPorDefecto) : new Vigilante(parametros, base);
    }
}
