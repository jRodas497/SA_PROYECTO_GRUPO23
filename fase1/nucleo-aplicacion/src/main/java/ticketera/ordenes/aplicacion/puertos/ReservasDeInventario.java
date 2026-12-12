package ticketera.ordenes.aplicacion.puertos;

import java.time.Instant;
import java.util.UUID;

/**
 * Lo que Órdenes necesita de Inventario para crear una orden. Lo implementa un adaptador sobre GestionReservas,
 * que corre en su propia transacción del esquema inventario.
 */
public interface ReservasDeInventario {

    record ReservaVigente(UUID reservaId, String eventoId, String asientoId, String zonaId, Instant expiresAt) {
    }

    /**
     * La reserva si es del comprador y sigue vigente. Lanza ErrorOrdenes NO_ENCONTRADO si no existe o es de otro
     * comprador, y RESERVA_NO_VIGENTE si venció, se liberó o ya se confirmó.
     */
    ReservaVigente obtenerVigente(UUID reservaId, String compradorId);
}
