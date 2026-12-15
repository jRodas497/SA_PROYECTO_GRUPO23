package ticketera.pagos.dominio;

/**
 * Estados de un pago. PENDIENTE solo existe con el modo APROBAR_TARDE; REVERTIDO es la compensación de un pago
 * aprobado cuya reserva ya había vencido.
 */
public enum EstadoPago {
    PENDIENTE,
    APROBADO,
    RECHAZADO,
    REVERTIDO
}
