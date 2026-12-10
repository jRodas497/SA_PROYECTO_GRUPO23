package ticketera.notificaciones.dominio;

import java.time.Instant;
import java.util.UUID;

/** Evento de dominio que se publica cuando se emite un boleto; no lleva el código QR */
public record BoletoEmitido(
        UUID boletoId,
        UUID ordenId,
        UUID reservaId,
        String eventoId,
        String asientoId,
        String compradorId,
        Instant ocurridoEn) {

    /** de crea el evento a partir del boleto recién emitido */
    public static BoletoEmitido de(Boleto b) {
        return new BoletoEmitido(b.boletoId(), b.ordenId(), b.reservaId(), b.eventoId(), b.asientoId(),
                b.compradorId(), b.emitidoEn());
    }
}
