package ticketera.ordenes.dominio;

import java.util.EnumSet;
import java.util.Set;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;

/**
 * Estados de la orden, que también son los pasos de la Saga orquestada. Cada paso se guarda antes de llamar al
 * módulo siguiente, así que después de un reinicio se sabe dónde quedó la compra.
 *
 * <pre>
 * PENDIENTE_PAGO ─pago aprobado─▶ PAGO_APROBADO ─▶ CONFIRMANDO_ASIENTO ─CONFIRMADA─▶ PENDIENTE_BOLETO ─▶ COMPLETADA
 *       │                                                  └─NO_VIGENTE─▶ COMPENSANDO ─▶ COMPENSADA
 *       ├─pago rechazado──▶ RECHAZADA                                          ▲
 *       └─reserva vencida─▶ EXPIRADA ────────pago tardío───────────────────────┘
 * </pre>
 *
 * <ul>
 *   <li>Finales: COMPLETADA, RECHAZADA, EXPIRADA y COMPENSADA (pago aprobado sin asiento, ya revertido). EXPIRADA
 *       es final mientras no llegue un pago: si llega tarde, se revierte y la orden termina COMPENSADA.</li>
 *   <li>Intermedios: PAGO_APROBADO, CONFIRMANDO_ASIENTO, PENDIENTE_BOLETO y COMPENSANDO. Al cliente se le muestran
 *       como EN_PROCESO, y la recuperación los retoma después de un reinicio.</li>
 * </ul>
 */
public enum EstadoOrden {
    PENDIENTE_PAGO,
    PAGO_APROBADO,
    CONFIRMANDO_ASIENTO,
    PENDIENTE_BOLETO,
    COMPLETADA,
    COMPENSANDO,
    RECHAZADA,
    EXPIRADA,
    COMPENSADA;

    /** Los estados a los que la Saga puede llevar la orden desde este. */
    public Set<EstadoOrden> siguientes() {
        return switch (this) {
            case PENDIENTE_PAGO -> EnumSet.of(PAGO_APROBADO, RECHAZADA, EXPIRADA);
            case PAGO_APROBADO -> EnumSet.of(CONFIRMANDO_ASIENTO);
            case CONFIRMANDO_ASIENTO -> EnumSet.of(PENDIENTE_BOLETO, COMPENSANDO);
            case PENDIENTE_BOLETO -> EnumSet.of(COMPLETADA);
            case EXPIRADA -> EnumSet.of(COMPENSANDO);
            case COMPENSANDO -> EnumSet.of(COMPENSADA);
            case COMPLETADA, RECHAZADA, COMPENSADA -> EnumSet.noneOf(EstadoOrden.class);
        };
    }

    public boolean puedePasarA(EstadoOrden destino) {
        return siguientes().contains(destino);
    }

    /** Lanza TRANSICION_INVALIDA si la Saga intenta un paso que no existe: indica un defecto, no un dato del cliente. */
    public void validarPasoA(EstadoOrden destino) {
        if (!puedePasarA(destino)) {
            throw new ErrorOrdenes(Motivo.TRANSICION_INVALIDA, "una orden " + this + " no puede pasar a " + destino);
        }
    }

    public boolean esFinal() {
        return this == COMPLETADA || this == RECHAZADA || this == EXPIRADA || this == COMPENSADA;
    }

    /** Los pasos en los que la Saga está trabajando; si una orden se queda en uno, la recuperación la retoma. */
    public static Set<EstadoOrden> intermedios() {
        return EnumSet.of(PAGO_APROBADO, CONFIRMANDO_ASIENTO, PENDIENTE_BOLETO, COMPENSANDO);
    }
}
