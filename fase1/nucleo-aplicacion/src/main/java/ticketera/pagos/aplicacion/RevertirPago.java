package ticketera.pagos.aplicacion;

import static ticketera.pagos.dominio.ErrorPagos.requerido;

import java.time.Clock;
import java.util.UUID;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.pagos.dominio.EstadoPago;

/**
 * Puerto de compensación para el orquestador: revierte el pago aprobado de una orden cuya reserva ya venció.
 * Es idempotente: repetirlo responde REVERTIDO sin cambiar nada.
 */
public class RevertirPago {

    public enum Resultado { REVERTIDO, SIN_PAGO_APROBADO }

    private final RepositorioPagos pagos;
    private final Transacciones transacciones;
    private final Clock reloj;

    public RevertirPago(RepositorioPagos pagos, Transacciones transacciones, Clock reloj) {
        this.pagos = pagos;
        this.transacciones = transacciones;
        this.reloj = reloj;
    }

    public Resultado ejecutar(UUID ordenId) {
        requerido(ordenId, "ordenId");
        return transacciones.ejecutar(() -> {
            if (pagos.revertirSiAprobado(ordenId, reloj.instant())) {
                return Resultado.REVERTIDO;
            }
            boolean yaRevertido = pagos.buscarPorOrden(ordenId)
                    .filter(pago -> pago.estado() == EstadoPago.REVERTIDO)
                    .isPresent();
            return yaRevertido ? Resultado.REVERTIDO : Resultado.SIN_PAGO_APROBADO;
        });
    }
}
