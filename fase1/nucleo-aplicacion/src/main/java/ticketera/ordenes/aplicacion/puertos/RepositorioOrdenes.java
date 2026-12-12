package ticketera.ordenes.aplicacion.puertos;

import java.util.Optional;
import java.util.UUID;
import ticketera.ordenes.dominio.Orden;

/** Órdenes guardadas en el esquema ordenes. Hay como máximo una orden por reserva. */
public interface RepositorioOrdenes {

    /** Guarda la orden si su reserva todavía no tiene una; devuelve false si ya la tenía (otra solicitud ganó). */
    boolean insertarSiNoExiste(Orden orden);

    Optional<Orden> buscar(UUID ordenId);

    Optional<Orden> buscarPorReserva(UUID reservaId);
}
