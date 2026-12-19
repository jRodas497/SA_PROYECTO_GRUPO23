package ticketera.ordenes.aplicacion.puertos;

/**
 * ResultadoSinConfirmar indica que otro módulo no dio un resultado que decida el paso (no respondió, no alcanzó el
 * plazo o rechazó la llamada antes de atenderla), así que la orden no puede dar nada por hecho; los adaptadores de
 * los puertos de la Saga la extienden con el detalle de su falla
 */
public class ResultadoSinConfirmar extends RuntimeException {

    /** ResultadoSinConfirmar recibe el mensaje y la causa de la falla del adaptador */
    public ResultadoSinConfirmar(String mensaje, Throwable causa) {
        super(mensaje, causa);
    }
}
