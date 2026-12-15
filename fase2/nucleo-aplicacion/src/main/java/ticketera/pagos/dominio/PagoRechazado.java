package ticketera.pagos.dominio;

import java.time.Instant;
import java.util.UUID;

public record PagoRechazado(UUID pagoId, UUID ordenId, UUID reservaId, MotivoRechazo motivo, Instant ocurridoEn)
        implements EventoPagos {

    public static PagoRechazado de(Pago pago, Instant ocurridoEn) {
        return new PagoRechazado(pago.pagoId(), pago.ordenId(), pago.reservaId(), pago.motivo(), ocurridoEn);
    }
}
