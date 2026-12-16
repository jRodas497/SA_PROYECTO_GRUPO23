package ticketera.inventario.aplicacion.puertos;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ticketera.inventario.dominio.Reserva;

/**
 * Persistencia de las reservas. Confirmar, liberar y expirar compiten por la misma fila con la condición
 * estado = ACTIVA: si dos de ellas ocurren a la vez, solo una devuelve true.
 */
public interface RepositorioReservas {

    void insertar(Reserva reserva);

    Optional<Reserva> buscar(UUID reservaId);

    /** La reserva creada por un request anterior del mismo comprador, para responder reintentos. */
    Optional<Reserva> buscarPorSolicitud(String compradorId, String requestId);

    /** ACTIVA y expiresAt posterior a ahora → CONFIRMADA con esta orden. */
    boolean confirmarSiVigente(UUID reservaId, UUID ordenId, Instant ahora);

    /** ACTIVA → LIBERADA. */
    boolean liberarSiActiva(UUID reservaId, Instant ahora);

    /** ACTIVA y expiresAt no posterior a ahora → EXPIRADA. */
    boolean expirarSiVencida(UUID reservaId, Instant ahora);

    /** Ids de reservas ACTIVA ya vencidas, las más antiguas primero. */
    List<UUID> vencidas(Instant ahora, int limite);
}
