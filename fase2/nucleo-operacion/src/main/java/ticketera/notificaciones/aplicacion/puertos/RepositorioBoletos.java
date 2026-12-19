package ticketera.notificaciones.aplicacion.puertos;

import java.util.Optional;
import java.util.UUID;
import ticketera.notificaciones.dominio.Boleto;

/** Persistencia de los boletos en el esquema de Notificaciones */
public interface RepositorioBoletos {

    /**
     * Guarda el boleto y su imagen QR solo si no existe otro de la misma orden, reserva o asiento.
     * La comprobación es atómica: entre llamadas simultáneas, una sola devuelve true.
     */
    boolean insertarSiNoExiste(Boleto boleto, String imagenQr);

    Optional<Boleto> buscarPorOrden(UUID ordenId);

    /** La imagen SVG del código QR de una orden */
    Optional<String> imagenQrDeOrden(UUID ordenId);
}
