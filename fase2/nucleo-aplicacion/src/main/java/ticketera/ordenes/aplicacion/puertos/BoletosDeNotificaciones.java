package ticketera.ordenes.aplicacion.puertos;

import java.util.Optional;
import java.util.UUID;
import ticketera.ordenes.dominio.Orden;

/** Lo que Órdenes pide a Notificaciones, en el mismo proceso: emitir el boleto y leer su código QR. */
public interface BoletosDeNotificaciones {

    /** Emite el boleto de la orden y devuelve su id. Es idempotente por orden. Solo se llama con el asiento vendido. */
    String emitir(Orden orden);

    /** El contenido del QR del boleto de la orden, si ya se emitió. Es la credencial de entrada: no se registra en logs. */
    Optional<String> codigoQr(UUID ordenId);
}
