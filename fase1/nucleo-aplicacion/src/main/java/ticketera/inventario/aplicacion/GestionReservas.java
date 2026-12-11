package ticketera.inventario.aplicacion;

import static ticketera.inventario.dominio.ErrorInventario.requerido;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.Reserva;

/**
 * Puertos que Inventario ofrece al orquestador de Órdenes. Cada llamada usa su propia transacción del esquema
 * inventario y es idempotente, porque el orquestador puede repetirla después de un reinicio.
 */
public class GestionReservas {

    public record ReservaVigente(UUID reservaId, String eventoId, String asientoId, String zonaId, Instant expiresAt) {
    }

    public enum ResultadoConfirmacion { CONFIRMADA, NO_VIGENTE }

    public enum ResultadoLiberacion { LIBERADA, YA_LIBRE }

    private final RepositorioAsientos asientos;
    private final RepositorioReservas reservas;
    private final Transacciones transacciones;
    private final Clock reloj;

    public GestionReservas(RepositorioAsientos asientos, RepositorioReservas reservas, Transacciones transacciones,
            Clock reloj) {
        this.asientos = asientos;
        this.reservas = reservas;
        this.transacciones = transacciones;
        this.reloj = reloj;
    }

    /** Para CrearOrden: la reserva tiene que ser del comprador y seguir vigente. No revela reservas ajenas. */
    public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
        requerido(reservaId, "reservaId");
        requerido(compradorId, "compradorId");
        Reserva r = reservas.buscar(reservaId)
                .filter(encontrada -> encontrada.perteneceA(compradorId))
                .orElseThrow(() -> noEncontrada(reservaId));
        if (!r.vigente(reloj.instant())) {
            throw new ErrorInventario(Motivo.RESERVA_NO_VIGENTE,
                    "la reserva " + reservaId + " está " + r.estado() + " o venció en " + r.expiresAt());
        }
        return new ReservaVigente(r.reservaId(), r.eventoId(), r.asientoId(), r.zonaId(), r.expiresAt());
    }

    /**
     * Pago aprobado: confirma la reserva y vende el asiento, solo si la reserva sigue vigente. Si la expiración
     * ganó la carrera, responde NO_VIGENTE y el orquestador compensa el pago.
     */
    public ResultadoConfirmacion confirmar(UUID reservaId, UUID ordenId) {
        requerido(reservaId, "reservaId");
        requerido(ordenId, "ordenId");
        return transacciones.ejecutar(() -> {
            Reserva r = reservas.buscar(reservaId).orElseThrow(() -> noEncontrada(reservaId));
            if (reservas.confirmarSiVigente(reservaId, ordenId, reloj.instant())) {
                if (!asientos.venderSiReservadoPor(r.eventoId(), r.asientoId(), reservaId)) {
                    throw new ErrorInventario(Motivo.TRANSICION_INVALIDA,
                            "la reserva " + reservaId + " se confirmó, pero el asiento no apunta a ella");
                }
                return ResultadoConfirmacion.CONFIRMADA;
            }
            Reserva actual = reservas.buscar(reservaId).orElseThrow(() -> noEncontrada(reservaId));
            boolean yaConfirmadaPorEsta = actual.estado() == EstadoReserva.CONFIRMADA && ordenId.equals(actual.ordenId());
            return yaConfirmadaPorEsta ? ResultadoConfirmacion.CONFIRMADA : ResultadoConfirmacion.NO_VIGENTE;
        });
    }

    /** Compensación por pago rechazado: libera la reserva y el asiento. Una reserva vendida no se libera. */
    public ResultadoLiberacion liberar(UUID reservaId) {
        requerido(reservaId, "reservaId");
        return transacciones.ejecutar(() -> {
            Reserva r = reservas.buscar(reservaId).orElseThrow(() -> noEncontrada(reservaId));
            if (reservas.liberarSiActiva(reservaId, reloj.instant())) {
                asientos.liberarSiReservadoPor(r.eventoId(), r.asientoId(), reservaId);
                return ResultadoLiberacion.LIBERADA;
            }
            Reserva actual = reservas.buscar(reservaId).orElseThrow(() -> noEncontrada(reservaId));
            if (actual.estado() == EstadoReserva.CONFIRMADA) {
                throw new ErrorInventario(Motivo.TRANSICION_INVALIDA,
                        "la reserva " + reservaId + " ya está vendida a la orden " + actual.ordenId());
            }
            return ResultadoLiberacion.YA_LIBRE;
        });
    }

    private static ErrorInventario noEncontrada(UUID reservaId) {
        return new ErrorInventario(Motivo.NO_ENCONTRADO, "no existe la reserva " + reservaId);
    }
}
