package ticketera.ordenes.aplicacion.puertos;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

/**
 * Órdenes guardadas en el esquema ordenes. Hay como máximo una orden por reserva. El estado de la orden es el
 * estado de su Saga: cada cambio es condicional, así que dos procesos que intentan el mismo paso no lo repiten.
 */
public interface RepositorioOrdenes {

    /** Guarda la orden si su reserva todavía no tiene una; devuelve false si ya la tenía (otra solicitud ganó). */
    boolean insertarSiNoExiste(Orden orden);

    Optional<Orden> buscar(UUID ordenId);

    Optional<Orden> buscarPorReserva(UUID reservaId);

    /**
     * Cambia el estado solo si la orden sigue en {@code desde} y deja el paso en el historial de la Saga, en la misma
     * sentencia. Devuelve false si otro proceso ya la movió.
     */
    boolean transicionar(UUID ordenId, EstadoOrden desde, EstadoOrden hacia, String motivo, Instant ahora);

    /** PENDIENTE_BOLETO pasa a COMPLETADA con su boleto, con las mismas reglas que transicionar. */
    boolean completar(UUID ordenId, String boletoId, Instant ahora);

    /** Anota que el cobro ya se pidió, para que la tarea de cobros no lo vuelva a pedir. */
    void marcarCobroSolicitado(UUID ordenId, Instant ahora);

    /**
     * sinCobroSolicitado devuelve las órdenes PENDIENTE_PAGO cuyo cobro todavía no se pidió y cuya reserva sigue
     * vigente en {@code ahora}, las más antiguas primero; el vencimiento se filtra en la consulta para que las
     * vencidas, que son las más antiguas, no ocupen el lote
     */
    List<Orden> sinCobroSolicitado(Instant ahora, int limite);

    /**
     * detenidas devuelve las órdenes que están en uno de los {@code estados} y no cambian desde antes de
     * {@code sinCambiosDesde}, las más antiguas primero; el filtro por estado se hace en la consulta para que las
     * órdenes que hoy no se pueden atender no ocupen el lote, y con una lista vacía no hay consulta
     */
    List<Orden> detenidas(Instant sinCambiosDesde, int limite, Set<EstadoOrden> estados);

    /**
     * conLiberacionPendiente devuelve las órdenes RECHAZADA con la liberación del asiento pendiente que no cambian
     * desde antes de {@code sinCambiosDesde}, las más antiguas primero
     */
    List<Orden> conLiberacionPendiente(Instant sinCambiosDesde, int limite);

    /**
     * terminarLiberacion apaga la bandera de liberación pendiente de la orden y devuelve false si ya estaba apagada
     */
    boolean terminarLiberacion(UUID ordenId, Instant ahora);

    /** El id de correlación de la petición que creó la orden, si se guardó. */
    Optional<String> correlacion(UUID ordenId);

    /** traza devuelve el traceparent de la petición que creó la orden; sin guardarlo no hay ninguno */
    default Optional<String> traza(UUID ordenId) {
        return Optional.empty();
    }
}
