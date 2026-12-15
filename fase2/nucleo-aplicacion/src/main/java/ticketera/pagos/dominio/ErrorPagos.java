package ticketera.pagos.dominio;

/** Error de negocio de Pagos. Pagos no tiene servicio gRPC: estos errores solo los ve el orquestador. */
public final class ErrorPagos extends RuntimeException {

    public enum Motivo {
        ARGUMENTO_INVALIDO,
        /** Se pidió un cambio de estado que el dominio no permite: indica un error de programación o datos corruptos. */
        TRANSICION_INVALIDA
    }

    private final Motivo motivo;

    public ErrorPagos(Motivo motivo, String mensaje) {
        super(mensaje);
        this.motivo = motivo;
    }

    public Motivo motivo() {
        return motivo;
    }

    public static String requerido(String valor, String campo) {
        if (valor == null || valor.isBlank()) {
            throw new ErrorPagos(Motivo.ARGUMENTO_INVALIDO, campo + " es obligatorio");
        }
        return valor;
    }

    public static <T> T requerido(T valor, String campo) {
        if (valor == null) {
            throw new ErrorPagos(Motivo.ARGUMENTO_INVALIDO, campo + " es obligatorio");
        }
        return valor;
    }
}
