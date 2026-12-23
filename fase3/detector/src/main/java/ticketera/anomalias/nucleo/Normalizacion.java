package ticketera.anomalias.nucleo;

import java.util.List;

/**
 * Lleva cada señal a desviaciones estándar respecto de su línea base. El bosque corta más en la dimensión de mayor rango:
 * sin esto, la señal con números más grandes taparía a las demás.
 */
public record Normalizacion(double[] media, double[] desviacion) {

    /**
     * Desviación mínima por señal: 10 % de cambio en latencia y tráfico, y 1 punto porcentual en errores. En una línea base
     * sin errores la desviación es cero, y sin este mínimo un solo error sería infinitamente raro.
     */
    private static final double[] MINIMA = {0.10, 0.01, 0.10};

    static Normalizacion de(List<Senales> observaciones) {
        int n = observaciones.size();
        double[] media = new double[MINIMA.length];
        double[] desviacion = new double[MINIMA.length];
        for (Senales s : observaciones) {
            double[] v = s.vector();
            for (int i = 0; i < media.length; i++) {
                media[i] += v[i] / n;
            }
        }
        for (Senales s : observaciones) {
            double[] v = s.vector();
            for (int i = 0; i < media.length; i++) {
                desviacion[i] += (v[i] - media[i]) * (v[i] - media[i]) / n;
            }
        }
        for (int i = 0; i < media.length; i++) {
            desviacion[i] = Math.max(Math.sqrt(desviacion[i]), MINIMA[i]);
        }
        return new Normalizacion(media, desviacion);
    }

    double[] aplicar(Senales senales) {
        double[] v = senales.vector();
        for (int i = 0; i < v.length; i++) {
            v[i] = (v[i] - media[i]) / desviacion[i];
        }
        return v;
    }
}
