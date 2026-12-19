package ticketera.ordenes.aplicacion.puertos;

import java.util.UUID;
import ticketera.ordenes.dominio.Orden;

/**
 * Lo que el orquestador pide a Pagos, en el mismo proceso. La respuesta del cobro no vuelve por aquí: llega como
 * PagoAprobado o PagoRechazado, porque un pago puede aprobarse mucho después (modo APROBAR_TARDE).
 */
public interface CobrosDePagos {

    /** Pide el cobro del total de la orden; es idempotente por orden, así que repetirlo no cobra dos veces. */
    void cobrar(Orden orden);

    /** Compensa el cobro de la orden si se aprobó; si no hubo cobro aprobado o ya se revirtió, no hace nada. */
    void revertir(UUID ordenId);

    /**
     * disponible indica si Pagos puede atender una llamada ahora; la Saga lo consulta para no insistir mientras un
     * circuito esté abierto, y un destino en el mismo proceso siempre está disponible
     */
    default boolean disponible() {
        return true;
    }
}
