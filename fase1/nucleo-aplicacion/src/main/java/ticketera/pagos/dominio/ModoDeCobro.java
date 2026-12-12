package ticketera.pagos.dominio;

/**
 * Comportamiento de la pasarela simulada, para probar cada camino de la Saga.
 *
 * <ul>
 *   <li>APROBAR: aprueba al cobrar.</li>
 *   <li>RECHAZAR y RECHAZAR_FONDOS: rechaza con TARJETA_RECHAZADA o FONDOS_INSUFICIENTES.</li>
 *   <li>APROBAR_TARDE: deja el pago pendiente y lo aprueba después del retraso configurado, cuando la reserva ya
 *       venció. Así se prueba la compensación del pago tardío.</li>
 * </ul>
 */
public enum ModoDeCobro {
    APROBAR,
    RECHAZAR,
    RECHAZAR_FONDOS,
    APROBAR_TARDE
}
