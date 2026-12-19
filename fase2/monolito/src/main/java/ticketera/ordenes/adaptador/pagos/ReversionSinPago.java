package ticketera.ordenes.adaptador.pagos;

import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;

/**
 * ReversionSinPago indica que Pagos no tiene un pago aprobado que revertir para una orden que se compensa, lo que
 * señala datos perdidos; la orden queda en COMPENSANDO hasta que alguien lo revise
 */
public final class ReversionSinPago extends ResultadoSinConfirmar {

    private final UUID ordenId;

    /** ReversionSinPago recibe la orden cuya compensación no tiene un pago aprobado */
    public ReversionSinPago(UUID ordenId) {
        super("Pagos no tiene un pago aprobado que revertir para la orden " + ordenId, null);
        this.ordenId = ordenId;
    }

    /** ordenId devuelve la orden que se estaba compensando */
    public UUID ordenId() {
        return ordenId;
    }
}
