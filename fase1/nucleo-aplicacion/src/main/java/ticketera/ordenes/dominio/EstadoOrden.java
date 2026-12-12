package ticketera.ordenes.dominio;

/**
 * Estados de la orden, que también son los pasos de la Saga orquestada.
 *
 * <ul>
 *   <li>Finales: COMPLETADA, RECHAZADA, EXPIRADA y COMPENSADA (pago aprobado después de vencer la reserva, ya revertido).</li>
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
    COMPENSADA
}
