package ticketera.inventario.dominio;

/**
 * Error de negocio de Inventario. El adaptador gRPC traduce cada motivo a un código de estado
 * (por ejemplo, ASIENTO_NO_DISPONIBLE a FAILED_PRECONDITION y NO_ENCONTRADO a NOT_FOUND).
 */
public final class ErrorInventario extends RuntimeException {

    public enum Motivo {
        ARGUMENTO_INVALIDO,
        NO_ENCONTRADO,
        ASIENTO_NO_DISPONIBLE,
        RESERVA_NO_VIGENTE,
        /** Se pidió un cambio de estado que el dominio no permite: indica un error de programación o datos corruptos. */
        TRANSICION_INVALIDA
    }

    private static final int LARGO_MAXIMO = 128;

    private final Motivo motivo;

    public ErrorInventario(Motivo motivo, String mensaje) {
        super(mensaje);
        this.motivo = motivo;
    }

    public Motivo motivo() {
        return motivo;
    }

    /** Valida un texto obligatorio (ids, request_id) y lo devuelve sin cambios. */
    public static String requerido(String valor, String campo) {
        if (valor == null || valor.isBlank()) {
            throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO, campo + " es obligatorio");
        }
        if (valor.length() > LARGO_MAXIMO) {
            throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO, campo + " supera " + LARGO_MAXIMO + " caracteres");
        }
        return valor;
    }

    public static <T> T requerido(T valor, String campo) {
        if (valor == null) {
            throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO, campo + " es obligatorio");
        }
        return valor;
    }
}
