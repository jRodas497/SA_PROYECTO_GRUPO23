package ticketera.ordenes.adaptador.notificaciones;

import java.util.Optional;
import java.util.UUID;
import ticketera.notificaciones.aplicacion.ConsultarBoleto;
import ticketera.notificaciones.aplicacion.EmitirBoleto;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.dominio.Orden;

/**
 * BoletosEnNotificaciones es el puerto de boletos de Órdenes sobre los casos de uso de Notificaciones, en el mismo
 * proceso. Vive en el monolito porque es el único módulo Maven que ve a la vez Órdenes y Notificaciones.
 */
public class BoletosEnNotificaciones implements BoletosDeNotificaciones {

    private final EmitirBoleto emitirBoleto;
    private final ConsultarBoleto consultarBoleto;

    /** BoletosEnNotificaciones recibe los casos de uso de emisión y de consulta de Notificaciones */
    public BoletosEnNotificaciones(EmitirBoleto emitirBoleto, ConsultarBoleto consultarBoleto) {
        this.emitirBoleto = emitirBoleto;
        this.consultarBoleto = consultarBoleto;
    }

    /** emitir pide el boleto de la orden con el asiento ya vendido; Notificaciones lo guarda y publica BoletoEmitido */
    @Override
    public String emitir(Orden orden) {
        EmitirBoleto.CompraConfirmada compra = new EmitirBoleto.CompraConfirmada(orden.ordenId(), orden.reservaId(),
                orden.eventoId(), orden.asientoId(), orden.compradorId());
        return emitirBoleto.ejecutar(compra).boleto().boletoId().toString();
    }

    /** codigoQr lee el contenido del QR del boleto de la orden, si ya existe */
    @Override
    public Optional<String> codigoQr(UUID ordenId) {
        return consultarBoleto.porOrden(ordenId).map(Boleto::codigoQr);
    }
}
