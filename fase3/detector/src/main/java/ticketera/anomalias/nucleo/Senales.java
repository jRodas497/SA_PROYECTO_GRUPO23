package ticketera.anomalias.nucleo;

/**
 * Una lectura de un servicio en un instante.
 *
 * @param latencia segundos, percentil 95 de las llamadas del último minuto
 * @param errores  proporción de llamadas que terminaron en un error del servidor, de 0 a 1
 * @param trafico  llamadas por segundo
 */
public record Senales(double latencia, double errores, double trafico) {

    public Senales {
        if (!(latencia >= 0) || !(errores >= 0 && errores <= 1) || !(trafico >= 0) || Double.isInfinite(latencia)
                || Double.isInfinite(trafico)) {
            throw new IllegalArgumentException("Señales fuera de rango: %s, %s, %s".formatted(latencia, errores, trafico));
        }
    }

    /**
     * Pasa la latencia y el tráfico a escala logarítmica: importa que se dupliquen, no cuántos milisegundos o llamadas
     * suben. Así un servicio de 5 ms y uno de 200 ms se miden igual. Los errores ya son una proporción.
     */
    double[] vector() {
        return new double[] {Math.log(Math.max(latencia, 0.001)), errores, Math.log1p(trafico)};
    }
}
