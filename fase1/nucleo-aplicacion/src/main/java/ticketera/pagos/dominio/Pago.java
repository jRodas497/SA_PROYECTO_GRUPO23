package ticketera.pagos.dominio;

import static ticketera.pagos.dominio.ErrorPagos.requerido;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import ticketera.pagos.dominio.ErrorPagos.Motivo;

/**
 * Cobro simulado de una orden. Hay un solo pago por orden: es la clave idempotente del intento de compra.
 *
 * <p>Invariante: tiene motivo si y solo si está RECHAZADO.
 *
 * @param aprobarEn cuándo se aprueba un pago PENDIENTE del modo APROBAR_TARDE; en los demás casos es null
 */
public record Pago(
        UUID pagoId,
        UUID ordenId,
        UUID reservaId,
        long montoCentavos,
        String moneda,
        EstadoPago estado,
        MotivoRechazo motivo,
        Instant aprobarEn,
        Instant creadoEn) {

    public Pago {
        requerido(pagoId, "pagoId");
        requerido(ordenId, "ordenId");
        requerido(reservaId, "reservaId");
        requerido(moneda, "moneda");
        requerido(estado, "estado");
        requerido(creadoEn, "creadoEn");
        if (montoCentavos < 0) {
            throw new ErrorPagos(Motivo.ARGUMENTO_INVALIDO, "el monto no puede ser negativo: " + montoCentavos);
        }
        if ((estado == EstadoPago.RECHAZADO) != (motivo != null)) {
            throw new ErrorPagos(Motivo.TRANSICION_INVALIDA, "un pago " + estado + " no puede tener motivo=" + motivo);
        }
    }

    /** Resultado del cobro según el modo de la pasarela simulada. */
    public static Pago cobrar(UUID pagoId, UUID ordenId, UUID reservaId, long montoCentavos, String moneda,
            ModoDeCobro modo, Duration retrasoTardio, Instant ahora) {
        requerido(modo, "modo");
        requerido(ahora, "ahora");
        return switch (modo) {
            case APROBAR -> new Pago(pagoId, ordenId, reservaId, montoCentavos, moneda, EstadoPago.APROBADO, null,
                    null, ahora);
            case RECHAZAR -> new Pago(pagoId, ordenId, reservaId, montoCentavos, moneda, EstadoPago.RECHAZADO,
                    MotivoRechazo.TARJETA_RECHAZADA, null, ahora);
            case RECHAZAR_FONDOS -> new Pago(pagoId, ordenId, reservaId, montoCentavos, moneda,
                    EstadoPago.RECHAZADO, MotivoRechazo.FONDOS_INSUFICIENTES, null, ahora);
            case APROBAR_TARDE -> new Pago(pagoId, ordenId, reservaId, montoCentavos, moneda, EstadoPago.PENDIENTE,
                    null, ahora.plus(requerido(retrasoTardio, "retrasoTardio")), ahora);
        };
    }

    /** Un pago PENDIENTE se aprueba cuando llega su hora. */
    public boolean listoParaAprobar(Instant ahora) {
        return estado == EstadoPago.PENDIENTE && aprobarEn != null && !ahora.isBefore(aprobarEn);
    }
}
