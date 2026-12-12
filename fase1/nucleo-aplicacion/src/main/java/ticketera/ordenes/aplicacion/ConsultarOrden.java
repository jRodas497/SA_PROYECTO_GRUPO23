package ticketera.ordenes.aplicacion;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import java.util.Optional;
import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

/**
 * Estado de una orden del comprador. Una orden de otro comprador se responde como inexistente. Si la orden está
 * COMPLETADA, trae también el código QR del boleto, que se lee de Notificaciones.
 */
public class ConsultarOrden {

    /** La orden y, si ya tiene boleto, su código QR. El QR es la credencial de entrada: no se registra en logs. */
    public record Consulta(Orden orden, Optional<String> codigoQr) {
    }

    private final RepositorioOrdenes ordenes;
    private final BoletosDeNotificaciones boletos;

    public ConsultarOrden(RepositorioOrdenes ordenes, BoletosDeNotificaciones boletos) {
        this.ordenes = ordenes;
        this.boletos = boletos;
    }

    public Consulta ejecutar(UUID ordenId, String compradorId) {
        requerido(ordenId, "ordenId");
        requerido(compradorId, "compradorId");
        Orden orden = ordenes.buscar(ordenId)
                .filter(o -> o.perteneceA(compradorId))
                .orElseThrow(() -> new ErrorOrdenes(Motivo.NO_ENCONTRADO, "no existe la orden " + ordenId));
        Optional<String> codigoQr = orden.estado() == EstadoOrden.COMPLETADA
                ? boletos.codigoQr(ordenId)
                : Optional.empty();
        return new Consulta(orden, codigoQr);
    }
}
