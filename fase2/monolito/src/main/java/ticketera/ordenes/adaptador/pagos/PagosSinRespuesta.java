package ticketera.ordenes.adaptador.pagos;

import io.grpc.Status;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;

/** PagosSinRespuesta indica que Pagos no dio un resultado, así que la orden no puede dar nada por hecho */
public final class PagosSinRespuesta extends ResultadoSinConfirmar {

    private final Status.Code codigo;

    /** PagosSinRespuesta recibe la operación, el código gRPC con que falló y la causa */
    public PagosSinRespuesta(String operacion, Status.Code codigo, Throwable causa) {
        super("Pagos no respondió " + operacion + ": " + codigo, causa);
        this.codigo = codigo;
    }

    /** codigo devuelve el código gRPC con que falló la llamada */
    public Status.Code codigo() {
        return codigo;
    }
}
