package ticketera.plataforma.configuracion;

/** DestinoDeInventarioInvalidoException indica que la propiedad del destino de Inventario tiene un valor desconocido */
public final class DestinoDeInventarioInvalidoException extends IllegalStateException {

    /** DestinoDeInventarioInvalidoException recibe el valor leído y arma el mensaje con los que se admiten */
    public DestinoDeInventarioInvalidoException(String recibido) {
        super("La propiedad " + DestinoDeInventario.PROPIEDAD + " solo admite en-proceso o grpc; se recibió '"
                + recibido + "'");
    }
}
