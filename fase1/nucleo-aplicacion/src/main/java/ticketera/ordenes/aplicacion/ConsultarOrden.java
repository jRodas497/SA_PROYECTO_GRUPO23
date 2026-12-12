package ticketera.ordenes.aplicacion;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.Orden;

/** Estado de una orden del comprador. Una orden de otro comprador se responde como inexistente. */
public class ConsultarOrden {

    private final RepositorioOrdenes ordenes;

    public ConsultarOrden(RepositorioOrdenes ordenes) {
        this.ordenes = ordenes;
    }

    public Orden ejecutar(UUID ordenId, String compradorId) {
        requerido(ordenId, "ordenId");
        requerido(compradorId, "compradorId");
        return ordenes.buscar(ordenId)
                .filter(orden -> orden.perteneceA(compradorId))
                .orElseThrow(() -> new ErrorOrdenes(Motivo.NO_ENCONTRADO, "no existe la orden " + ordenId));
    }
}
