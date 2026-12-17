package ticketera.ordenes.adaptador.inventario;

import io.grpc.Status;
import java.util.Objects;
import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;

/**
 * ReservasEnInventarioConResiliencia protege con reintentos, un bulkhead y un circuit breaker las llamadas del puerto
 * de reservas a Inventario. Las tres operaciones son idempotentes, así que todas se reintentan. Con el circuito abierto
 * o el bulkhead lleno lanza InventarioSinRespuesta sin llamar al servicio, y el rechazo de dominio de Inventario se
 * devuelve tal cual sin contar como falla
 */
public class ReservasEnInventarioConResiliencia implements ReservasDeInventario {

    private final ReservasDeInventario reservas;
    private final ProteccionDeLlamadas proteccion;

    /** ReservasEnInventarioConResiliencia recibe el cliente que envuelve y la protección de sus llamadas */
    public ReservasEnInventarioConResiliencia(ReservasDeInventario reservas, ProteccionDeLlamadas proteccion) {
        this.reservas = Objects.requireNonNull(reservas, "reservas");
        this.proteccion = Objects.requireNonNull(proteccion, "proteccion");
    }

    /** obtenerVigente pide la reserva vigente al cliente envuelto dentro de la protección */
    @Override
    public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
        return proteccion.ejecutar("ObtenerReservaVigente", () -> reservas.obtenerVigente(reservaId, compradorId));
    }

    /** confirmar pide la confirmación al cliente envuelto dentro de la protección */
    @Override
    public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
        return proteccion.ejecutar("ConfirmarReserva", () -> reservas.confirmar(reservaId, ordenId));
    }

    /** liberar pide la liberación al cliente envuelto dentro de la protección */
    @Override
    public void liberar(UUID reservaId) {
        proteccion.ejecutarSinResultado("LiberarReserva", () -> reservas.liberar(reservaId));
    }

    /** disponible indica que Inventario puede atender una llamada mientras el circuito no esté abierto */
    @Override
    public boolean disponible() {
        return proteccion.disponible();
    }

    /** esResultadoDeNegocio indica si la excepción es una respuesta definitiva de Inventario y no una falla */
    public static boolean esResultadoDeNegocio(Throwable falla) {
        return falla instanceof ErrorOrdenes;
    }

    /** esReintentable indica si la falla es una falta de respuesta de Inventario que no se debe a que está saturado */
    public static boolean esReintentable(Throwable falla) {
        return falla instanceof InventarioSinRespuesta sinRespuesta
                && sinRespuesta.codigo() != Status.Code.RESOURCE_EXHAUSTED;
    }

    /** envuelto devuelve el cliente al que delega */
    public ReservasDeInventario envuelto() {
        return reservas;
    }

    /** proteccion devuelve la protección que usa */
    public ProteccionDeLlamadas proteccion() {
        return proteccion;
    }
}
