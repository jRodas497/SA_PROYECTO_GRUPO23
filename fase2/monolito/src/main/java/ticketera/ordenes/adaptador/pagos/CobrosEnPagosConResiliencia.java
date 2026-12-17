package ticketera.ordenes.adaptador.pagos;

import io.grpc.Status;
import java.util.Objects;
import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;

/**
 * CobrosEnPagosConResiliencia protege con reintentos, un bulkhead y un circuit breaker las llamadas del puerto de
 * cobros a Pagos. Con el circuito abierto o el bulkhead lleno lanza PagosSinRespuesta sin llamar al servicio, así que
 * la orden queda pendiente o en compensación y el consumidor no se retiene
 */
public class CobrosEnPagosConResiliencia implements CobrosDePagos {

    private final CobrosDePagos cobros;
    private final ProteccionDeLlamadas proteccion;

    /** CobrosEnPagosConResiliencia recibe el cliente que envuelve y la protección de las llamadas a Pagos */
    public CobrosEnPagosConResiliencia(CobrosDePagos cobros, ProteccionDeLlamadas proteccion) {
        this.cobros = Objects.requireNonNull(cobros, "cobros");
        this.proteccion = Objects.requireNonNull(proteccion, "proteccion");
    }

    /** cobrar pide el cobro al cliente envuelto dentro de la protección */
    @Override
    public void cobrar(Orden orden) {
        proteccion.ejecutarSinResultado("CobrarOrden", () -> cobros.cobrar(orden));
    }

    /** revertir pide la reversión al cliente envuelto dentro de la protección */
    @Override
    public void revertir(UUID ordenId) {
        proteccion.ejecutarSinResultado("RevertirPago", () -> cobros.revertir(ordenId));
    }

    /** disponible indica que Pagos puede atender una llamada mientras el circuito no esté abierto */
    @Override
    public boolean disponible() {
        return proteccion.disponible();
    }

    /** esReintentable indica si la falla es una falta de respuesta de Pagos que no se debe a que Pagos está saturado */
    public static boolean esReintentable(Throwable falla) {
        return falla instanceof PagosSinRespuesta sinRespuesta
                && sinRespuesta.codigo() != Status.Code.RESOURCE_EXHAUSTED;
    }

    /** envuelto devuelve el cliente al que delega */
    public CobrosDePagos envuelto() {
        return cobros;
    }

    /** proteccion devuelve la protección que usa */
    public ProteccionDeLlamadas proteccion() {
        return proteccion;
    }
}
