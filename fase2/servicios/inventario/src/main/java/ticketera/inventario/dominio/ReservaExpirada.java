package ticketera.inventario.dominio;

import java.time.Instant;
import java.util.UUID;

public record ReservaExpirada(
        UUID reservaId,
        String eventoId,
        String asientoId,
        String compradorId,
        Instant ocurridoEn) implements EventoInventario {

    public static ReservaExpirada de(Reserva reserva, Instant ahora) {
        return new ReservaExpirada(reserva.reservaId(), reserva.eventoId(), reserva.asientoId(),
                reserva.compradorId(), ahora);
    }
}
