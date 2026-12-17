package ticketera.plataforma.configuracion;

/** DestinoDePagosInvalidoException indica que la propiedad del destino de Pagos tiene un valor desconocido */
public final class DestinoDePagosInvalidoException extends IllegalStateException {

    /** DestinoDePagosInvalidoException recibe el valor leído y arma el mensaje con los que se admiten */
    public DestinoDePagosInvalidoException(String recibido) {
        super("La propiedad " + DestinoDePagos.PROPIEDAD + " solo admite en-proceso o grpc; se recibió '"
                + recibido + "'");
    }
}
