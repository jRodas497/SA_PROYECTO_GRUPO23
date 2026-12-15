package ticketera.notificaciones.aplicacion;

import static ticketera.notificaciones.dominio.ErrorNotificaciones.requerido;

import java.util.Optional;
import java.util.UUID;
import ticketera.notificaciones.aplicacion.puertos.RepositorioBoletos;
import ticketera.notificaciones.dominio.Boleto;

/**
 * Puerto para que ConsultarOrden llene boleto_id y codigo_qr sin leer las tablas de Notificaciones.
 * Quien llama debe haber comprobado antes que la orden es del usuario.
 */
public class ConsultarBoleto {

    private final RepositorioBoletos boletos;

    public ConsultarBoleto(RepositorioBoletos boletos) {
        this.boletos = boletos;
    }

    public Optional<Boleto> porOrden(UUID ordenId) {
        return boletos.buscarPorOrden(requerido(ordenId, "ordenId"));
    }
}
