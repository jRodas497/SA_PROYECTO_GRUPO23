package ticketera.notificaciones.dominio;

import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Boleto de un asiento comprado. Hay como máximo uno por orden y uno por asiento de un evento.
 *
 * @param codigoQr contenido del código QR; es la credencial de entrada, así que no se registra en logs ni viaja en eventos
 */
public record Boleto(
        UUID boletoId,
        UUID ordenId,
        UUID reservaId,
        String eventoId,
        String asientoId,
        String compradorId,
        String codigoQr,
        Instant emitidoEn) {

    /** FORMATO_QR es versión, id del boleto y un secreto aleatorio en base64url, separados por punto */
    private static final Pattern FORMATO_QR = Pattern.compile("TKT1\\.[0-9a-f-]{36}\\.[A-Za-z0-9_-]{22,}");

    public Boleto {
        ErrorNotificaciones.requerido(boletoId, "boletoId");
        ErrorNotificaciones.requerido(ordenId, "ordenId");
        ErrorNotificaciones.requerido(reservaId, "reservaId");
        ErrorNotificaciones.requerido(eventoId, "eventoId");
        ErrorNotificaciones.requerido(asientoId, "asientoId");
        ErrorNotificaciones.requerido(compradorId, "compradorId");
        ErrorNotificaciones.requerido(codigoQr, "codigoQr");
        ErrorNotificaciones.requerido(emitidoEn, "emitidoEn");
        if (!tieneFormatoDeCodigo(codigoQr)) {
            throw new ErrorNotificaciones(ErrorNotificaciones.Motivo.ARGUMENTO_INVALIDO, "codigoQr con formato inválido");
        }
    }

    /** codigoPara arma el contenido del QR de un boleto con su secreto aleatorio */
    public static String codigoPara(UUID boletoId, String secreto) {
        return "TKT1." + boletoId + "." + secreto;
    }

    /** tieneFormatoDeCodigo indica si un texto leído de un QR podría ser un boleto; no dice si existe */
    public static boolean tieneFormatoDeCodigo(String texto) {
        return FORMATO_QR.matcher(texto).matches();
    }

    /** esDeLaMismaCompra indica si otro pedido de emisión describe exactamente la compra de este boleto */
    public boolean esDeLaMismaCompra(UUID orden, UUID reserva, String evento, String asiento, String comprador) {
        return ordenId.equals(orden) && reservaId.equals(reserva) && eventoId.equals(evento)
                && asientoId.equals(asiento) && compradorId.equals(comprador);
    }

    /** toString omite el código QR para que no llegue a los registros por accidente */
    @Override
    public String toString() {
        return "Boleto[boletoId=" + boletoId + ", ordenId=" + ordenId + ", eventoId=" + eventoId
                + ", asientoId=" + asientoId + "]";
    }
}
