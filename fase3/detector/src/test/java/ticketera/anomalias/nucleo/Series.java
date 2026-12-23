package ticketera.anomalias.nucleo;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Series sintéticas con semilla, para probar sin Prometheus. No sirven para calibrar. */
public final class Series {

    private Series() {
    }

    /** Un servicio sano: 20 ms de p95 con 5 % de ruido, tráfico que sube y baja entre 12 y 28, y sin errores. */
    public static Senales normal(int i, Random azar) {
        double trafico = 20 + 8 * Math.sin(i / 27.0) + azar.nextGaussian();
        return new Senales(0.020 * (1 + 0.05 * azar.nextGaussian()), 0, trafico);
    }

    public static List<Senales> normales(int cuantas, long semilla) {
        Random azar = new Random(semilla);
        List<Senales> lecturas = new ArrayList<>();
        for (int i = 0; i < cuantas; i++) {
            lecturas.add(normal(i, azar));
        }
        return lecturas;
    }
}
