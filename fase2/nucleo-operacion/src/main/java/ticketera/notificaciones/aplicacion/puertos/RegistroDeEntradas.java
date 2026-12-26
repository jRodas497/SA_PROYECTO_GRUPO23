package ticketera.notificaciones.aplicacion.puertos;

import java.util.Optional;
import java.util.UUID;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.notificaciones.dominio.UsoDeBoleto;

/** Uso de los boletos en la entrada, en el esquema de Notificaciones */
public interface RegistroDeEntradas {

    /** El boleto cuyo QR tiene exactamente este contenido */
    Optional<Boleto> buscarPorCodigo(String codigoQr);

    /**
     * Marca el boleto como usado solo si nadie lo usó antes. La comprobación y la escritura son una sola operación
     * atómica: entre escaneos simultáneos, uno solo devuelve true.
     */
    boolean marcarUsado(UUID boletoId, UsoDeBoleto uso);

    /** El uso guardado de un boleto, vacío si todavía no entró nadie con él */
    Optional<UsoDeBoleto> usoDe(UUID boletoId);
}
