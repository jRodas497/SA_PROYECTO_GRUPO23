package ticketera.ordenes.adaptador.pagos;

import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.dominio.Orden;
import ticketera.pagos.aplicacion.CobrarOrden;
import ticketera.pagos.aplicacion.RevertirPago;

/**
 * Puerto de cobros de la Saga sobre los casos de uso de Pagos, en el mismo proceso. Pagos abre su propia
 * transacción del esquema pagos; el resultado del cobro no se usa aquí, porque llega como evento.
 */
public class CobrosEnPagos implements CobrosDePagos {

    private final CobrarOrden cobrarOrden;
    private final RevertirPago revertirPago;

    public CobrosEnPagos(CobrarOrden cobrarOrden, RevertirPago revertirPago) {
        this.cobrarOrden = cobrarOrden;
        this.revertirPago = revertirPago;
    }

    @Override
    public void cobrar(Orden orden) {
        cobrarOrden.ejecutar(new CobrarOrden.SolicitudDeCobro(orden.ordenId(), orden.reservaId(),
                orden.total().centavos(), orden.total().moneda()));
    }

    @Override
    public void revertir(UUID ordenId) {
        revertirPago.ejecutar(ordenId);
    }
}
