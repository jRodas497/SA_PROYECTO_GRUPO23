package ticketera.ordenes.dominio;

/**
 * Error de negocio de Órdenes. Sus motivos son los mismos `reason` de la tabla de errores de proto/README.md,
 * así que el adaptador gRPC los traduce igual que los de Inventario.
 */
public final class ErrorOrdenes extends RuntimeException {

    public enum Motivo {
        ARGUMENTO_INVALIDO,
        NO_ENCONTRADO,
        RESERVA_NO_VIGENTE,
        /** Se pidió un cambio de estado que el dominio no permite: indica un error de programación o datos corruptos. */
        TRANSICION_INVALIDA
    }

    private static final int LARGO_MAXIMO = 128;

    private final Motivo motivo;

    public ErrorOrdenes(Motivo motivo, String mensaje) {
        super(mensaje);
        this.motivo = motivo;
    }

    public Motivo motivo() {
        return motivo;
    }

    /** Valida un texto obligatorio (ids, clave de idempotencia) y lo devuelve sin cambios. */
    public static String requerido(String valor, String campo) {
        if (valor == null || valor.isBlank()) {
            throw new ErrorOrdenes(Motivo.ARGUMENTO_INVALIDO, campo + " es obligatorio");
        }
        if (valor.length() > LARGO_MAXIMO) {
            throw new ErrorOrdenes(Motivo.ARGUMENTO_INVALIDO, campo + " supera " + LARGO_MAXIMO + " caracteres");
        }
        return valor;
    }

    public static <T> T requerido(T valor, String campo) {
        if (valor == null) {
            throw new ErrorOrdenes(Motivo.ARGUMENTO_INVALIDO, campo + " es obligatorio");
        }
        return valor;
    }
}
