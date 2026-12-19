package ticketera.ordenes.dominio;

import java.time.Instant;
import java.util.UUID;

/** Evento de dominio de Órdenes: es la solicitud de pago. La clave Kafka es el reservaId, como en Inventario. */
public record OrdenCreada(
        UUID ordenId,
        UUID reservaId,
        String eventoId,
        String asientoId,
        String compradorId,
        Dinero total,
        Instant ocurridoEn) {

    public static OrdenCreada de(Orden orden) {
        return new OrdenCreada(orden.ordenId(), orden.reservaId(), orden.eventoId(), orden.asientoId(),
                orden.compradorId(), orden.total(), orden.creadaEn());
    }
}
