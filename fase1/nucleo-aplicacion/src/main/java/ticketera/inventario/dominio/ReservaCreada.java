package ticketera.inventario.dominio;

import java.time.Instant;
import java.util.UUID;

public record ReservaCreada(
        UUID reservaId,
        String eventoId,
        String asientoId,
        String zonaId,
        String compradorId,
        Instant expiresAt,
        Instant ocurridoEn) implements EventoInventario {

    public static ReservaCreada de(Reserva reserva) {
        return new ReservaCreada(reserva.reservaId(), reserva.eventoId(), reserva.asientoId(), reserva.zonaId(),
                reserva.compradorId(), reserva.expiresAt(), reserva.creadaEn());
    }
}
