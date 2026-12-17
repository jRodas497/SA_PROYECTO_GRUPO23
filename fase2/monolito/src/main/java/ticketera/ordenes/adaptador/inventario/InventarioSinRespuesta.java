package ticketera.ordenes.adaptador.inventario;

import io.grpc.Status;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;

/** InventarioSinRespuesta indica que Inventario no dio un resultado, así que la orden no puede dar nada por hecho */
public final class InventarioSinRespuesta extends ResultadoSinConfirmar {

    private final Status.Code codigo;

    /** InventarioSinRespuesta recibe la operación, el código gRPC con que falló y la causa */
    public InventarioSinRespuesta(String operacion, Status.Code codigo, Throwable causa) {
        super("Inventario no respondió " + operacion + ": " + codigo, causa);
        this.codigo = codigo;
    }

    /** codigo devuelve el código gRPC con que falló la llamada */
    public Status.Code codigo() {
        return codigo;
    }
}
