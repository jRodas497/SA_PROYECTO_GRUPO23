package ticketera.ordenes.aplicacion.puertos;

import java.time.Instant;
import java.util.UUID;

/**
 * Lo que Órdenes necesita de Inventario: validar la reserva al crear la orden y, en la Saga, vender o devolver el
 * asiento. Lo implementa un adaptador sobre GestionReservas; cada llamada corre en su propia transacción del esquema
 * inventario y es idempotente, porque el orquestador la repite después de un reinicio.
 */
public interface ReservasDeInventario {

    record ReservaVigente(UUID reservaId, String eventoId, String asientoId, String zonaId, Instant expiresAt) {
    }

    enum Confirmacion { CONFIRMADA, NO_VIGENTE }

    /**
     * La reserva si es del comprador y sigue vigente. Lanza ErrorOrdenes NO_ENCONTRADO si no existe o es de otro
     * comprador, y RESERVA_NO_VIGENTE si venció, se liberó o ya se confirmó.
     */
    ReservaVigente obtenerVigente(UUID reservaId, String compradorId);

    /** Vende el asiento a la orden si la reserva sigue vigente; repetirlo con la misma orden responde CONFIRMADA. */
    Confirmacion confirmar(UUID reservaId, UUID ordenId);

    /** Devuelve el asiento si la reserva sigue activa; si ya estaba libre o vencida no hace nada. */
    void liberar(UUID reservaId);

    /**
     * disponible indica si Inventario puede atender una llamada ahora; la Saga lo consulta para no insistir mientras
     * un circuito esté abierto, y un destino en el mismo proceso siempre está disponible
     */
    default boolean disponible() {
        return true;
    }
}
