package ticketera.notificaciones.dominio;

/** Error de negocio de Notificaciones */
public final class ErrorNotificaciones extends RuntimeException {

    public enum Motivo {
        ARGUMENTO_INVALIDO,
        /** El asiento ya tiene boleto de otra orden: indica un defecto en la Saga, no algo que se arregle reintentando */
        ASIENTO_YA_EMITIDO,
        /** La orden ya tiene boleto, pero ahora se pide con otros datos */
        ORDEN_CON_OTROS_DATOS
    }

    private final Motivo motivo;

    public ErrorNotificaciones(Motivo motivo, String mensaje) {
        super(mensaje);
        this.motivo = motivo;
    }

    public Motivo motivo() {
        return motivo;
    }

    /** requerido rechaza un valor nulo o un texto vacío y lo devuelve sin cambios */
    public static <T> T requerido(T valor, String campo) {
        if (valor == null || (valor instanceof String texto && texto.isBlank())) {
            throw new ErrorNotificaciones(Motivo.ARGUMENTO_INVALIDO, campo + " es obligatorio");
        }
        return valor;
    }
}
