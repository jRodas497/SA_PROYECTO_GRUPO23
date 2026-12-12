package ticketera.pagos.aplicacion.puertos;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ticketera.pagos.dominio.Pago;

/** Pagos guardados en el esquema pagos. Hay como máximo un pago por orden; las transiciones son condicionales. */
public interface RepositorioPagos {

    /** Guarda el pago si la orden todavía no tiene uno; devuelve false si ya lo tenía. */
    boolean insertarSiNoExiste(Pago pago);

    Optional<Pago> buscarPorOrden(UUID ordenId);

    /** Pagos PENDIENTE cuya hora de aprobación ya llegó, los más antiguos primero. */
    List<Pago> pendientesPorAprobar(Instant ahora, int limite);

    /** PENDIENTE → APROBADO; false si ya no estaba pendiente. */
    boolean aprobarSiPendiente(UUID pagoId, Instant ahora);

    /** APROBADO → REVERTIDO; false si el pago de la orden no estaba aprobado. */
    boolean revertirSiAprobado(UUID ordenId, Instant ahora);
}
