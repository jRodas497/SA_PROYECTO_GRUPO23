package ticketera.inventario.aplicacion.puertos;

import java.time.Instant;
import java.util.Map;

/** ConteoDeAsientos lee de una sola vez cuántos asientos disponibles y reservados tiene cada evento */
public interface ConteoDeAsientos {

    /** ConteoPorEvento guarda los asientos disponibles y los que tienen una reserva vigente de un evento */
    record ConteoPorEvento(long disponibles, long reservados) {
    }

    /** porEvento devuelve los eventos con algún asiento por vender o por expirar, con su conteo al instante dado */
    Map<String, ConteoPorEvento> porEvento(Instant ahora);
}
