package ticketera.anomalias.nucleo;

/**
 * Parámetros del bosque y de su uso. Se guardan con el modelo: cambiarlos exige calibrar otra vez.
 *
 * @param arboles          número de árboles del bosque
 * @param muestra          puntos que guarda cada árbol
 * @param ventana          lecturas seguidas que forman un punto (shingle): el bosque ve la forma, no un instante suelto
 * @param semilla          hace que el mismo historial dé siempre los mismos puntajes
 * @param calentamiento    lecturas que se juntan antes de puntuar un servicio que no tiene línea base
 * @param limiteSinAprender lecturas anómalas seguidas que el bosque no aprende; después las toma como la nueva normalidad
 */
public record Parametros(int arboles, int muestra, int ventana, long semilla, int calentamiento, int limiteSinAprender) {

    public Parametros {
        if (arboles < 1 || muestra < 2 || ventana < 1 || calentamiento < muestra + ventana || limiteSinAprender < 1) {
            throw new IllegalArgumentException("Parámetros del bosque no válidos");
        }
    }
}
