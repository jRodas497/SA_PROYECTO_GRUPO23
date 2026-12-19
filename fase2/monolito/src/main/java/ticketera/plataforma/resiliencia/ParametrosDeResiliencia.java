package ticketera.plataforma.resiliencia;

import java.time.Duration;

/**
 * ParametrosDeResiliencia reúne los valores de reintentos, circuit breaker y bulkhead que protegen las llamadas a un
 * servicio remoto
 */
public record ParametrosDeResiliencia(
        int intentosMaximos,
        Duration esperaInicial,
        double multiplicador,
        double jitter,
        int ventana,
        int minimoLlamadas,
        int umbralFallas,
        int umbralLentas,
        Duration llamadaLenta,
        Duration esperaAbierto,
        int llamadasPrueba,
        int concurrentes,
        Duration esperaBulkhead) {

    /** ParametrosDeResiliencia rechaza al arrancar un valor ausente o fuera de su rango */
    public ParametrosDeResiliencia {
        minimo(intentosMaximos, 1, "intentos-maximos");
        positiva(esperaInicial, "espera-inicial");
        if (esperaInicial.toMillis() < 1) {
            throw new IllegalArgumentException("La propiedad espera-inicial tiene que ser al menos 1 milisegundo");
        }
        if (!(multiplicador >= 1.0)) {
            throw new IllegalArgumentException(
                    "La propiedad multiplicador tiene que ser mayor o igual que 1 para que la espera no se achique");
        }
        if (!(jitter >= 0.0 && jitter < 1.0)) {
            throw new IllegalArgumentException("La propiedad jitter tiene que estar entre 0 y menos de 1");
        }
        minimo(ventana, 1, "ventana");
        minimo(minimoLlamadas, 1, "minimo-llamadas");
        if (minimoLlamadas > ventana) {
            throw new IllegalArgumentException("La propiedad minimo-llamadas no puede ser mayor que la ventana");
        }
        porcentaje(umbralFallas, "umbral-fallas");
        porcentaje(umbralLentas, "umbral-lentas");
        positiva(llamadaLenta, "llamada-lenta");
        positiva(esperaAbierto, "espera-abierto");
        minimo(llamadasPrueba, 1, "llamadas-prueba");
        minimo(concurrentes, 1, "concurrentes");
        if (esperaBulkhead == null || esperaBulkhead.isNegative()) {
            throw new IllegalArgumentException("La propiedad espera-bulkhead tiene que existir y no ser negativa");
        }
    }

    /** minimo falla con el nombre de la propiedad cuyo valor es menor que el mínimo */
    private static void minimo(int valor, int minimo, String propiedad) {
        if (valor < minimo) {
            throw new IllegalArgumentException("La propiedad " + propiedad + " tiene que ser al menos " + minimo);
        }
    }

    /** porcentaje falla con el nombre de la propiedad cuyo valor no está entre 1 y 100 */
    private static void porcentaje(int valor, String propiedad) {
        if (valor < 1 || valor > 100) {
            throw new IllegalArgumentException("La propiedad " + propiedad + " tiene que estar entre 1 y 100");
        }
    }

    /** positiva falla con el nombre de la propiedad cuya duración falta o no es positiva */
    private static void positiva(Duration valor, String propiedad) {
        if (valor == null || !valor.isPositive()) {
            throw new IllegalArgumentException("La propiedad " + propiedad + " tiene que existir y ser positiva");
        }
    }
}
