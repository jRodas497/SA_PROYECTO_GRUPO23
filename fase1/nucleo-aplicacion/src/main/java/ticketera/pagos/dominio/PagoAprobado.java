package ticketera.pagos.dominio;

import java.time.Instant;
import java.util.UUID;

public record PagoAprobado(UUID pagoId, UUID ordenId, UUID reservaId, long montoCentavos, String moneda,
        Instant ocurridoEn) implements EventoPagos {

    public static PagoAprobado de(Pago pago, Instant ocurridoEn) {
        return new PagoAprobado(pago.pagoId(), pago.ordenId(), pago.reservaId(), pago.montoCentavos(),
                pago.moneda(), ocurridoEn);
    }
}
