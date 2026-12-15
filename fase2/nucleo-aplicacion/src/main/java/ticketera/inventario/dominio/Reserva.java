package ticketera.inventario.dominio;

import static ticketera.inventario.dominio.ErrorInventario.requerido;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import ticketera.inventario.dominio.ErrorInventario.Motivo;

/**
 * Reserva temporal de un asiento por un comprador. Vence {@link #DURACION} después de crearse.
 *
 * <p>Invariante: tiene ordenId si y solo si está CONFIRMADA.
 */
public record Reserva(
        UUID reservaId,
        String compradorId,
        String requestId,
        String eventoId,
        String asientoId,
        String zonaId,
        EstadoReserva estado,
        Instant creadaEn,
        Instant expiresAt,
        UUID ordenId) {

    public static final Duration DURACION = Duration.ofMinutes(10);

    public Reserva {
        requerido(reservaId, "reservaId");
        requerido(compradorId, "compradorId");
        requerido(requestId, "requestId");
        requerido(eventoId, "eventoId");
        requerido(asientoId, "asientoId");
        requerido(zonaId, "zonaId");
        requerido(estado, "estado");
        requerido(creadaEn, "creadaEn");
        requerido(expiresAt, "expiresAt");
        if (!expiresAt.isAfter(creadaEn)) {
            throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO, "expiresAt debe ser posterior a creadaEn");
        }
        if ((estado == EstadoReserva.CONFIRMADA) != (ordenId != null)) {
            throw new ErrorInventario(Motivo.TRANSICION_INVALIDA,
                    "una reserva " + estado + " no puede tener ordenId=" + ordenId);
        }
    }

    /** Reserva ACTIVA que vence diez minutos después de {@code ahora} (el reloj se inyecta para probarlo). */
    public static Reserva nueva(UUID reservaId, String compradorId, String requestId,
            String eventoId, String asientoId, String zonaId, Instant ahora) {
        requerido(ahora, "ahora");
        return new Reserva(reservaId, compradorId, requestId, eventoId, asientoId, zonaId,
                EstadoReserva.ACTIVA, ahora, ahora.plus(DURACION), null);
    }

    public boolean vigente(Instant ahora) {
        return estado == EstadoReserva.ACTIVA && ahora.isBefore(expiresAt);
    }

    public boolean vencida(Instant ahora) {
        return estado == EstadoReserva.ACTIVA && !ahora.isBefore(expiresAt);
    }

    public boolean perteneceA(String comprador) {
        return compradorId.equals(comprador);
    }

    /** ACTIVA y vigente → CONFIRMADA. Repetirlo con la misma orden no cambia nada, aunque ya haya vencido. */
    public Reserva confirmar(UUID orden, Instant ahora) {
        requerido(orden, "ordenId");
        if (estado == EstadoReserva.CONFIRMADA && orden.equals(ordenId)) {
            return this;
        }
        if (!vigente(ahora)) {
            throw new ErrorInventario(Motivo.RESERVA_NO_VIGENTE,
                    "la reserva " + reservaId + " está " + estado + " y vence en " + expiresAt);
        }
        return con(EstadoReserva.CONFIRMADA, orden);
    }

    /** ACTIVA y vencida → EXPIRADA. */
    public Reserva expirar(Instant ahora) {
        if (!vencida(ahora)) {
            throw new ErrorInventario(Motivo.TRANSICION_INVALIDA,
                    "la reserva " + reservaId + " no está vencida (" + estado + ", vence en " + expiresAt + ")");
        }
        return con(EstadoReserva.EXPIRADA, null);
    }

    /** ACTIVA → LIBERADA (compensación). Si ya terminó sin compra no cambia; una reserva confirmada no se libera. */
    public Reserva liberar() {
        return switch (estado) {
            case ACTIVA -> con(EstadoReserva.LIBERADA, null);
            case LIBERADA, EXPIRADA -> this;
            case CONFIRMADA -> throw new ErrorInventario(Motivo.TRANSICION_INVALIDA,
                    "la reserva " + reservaId + " ya está confirmada por la orden " + ordenId);
        };
    }

    private Reserva con(EstadoReserva nuevoEstado, UUID orden) {
        return new Reserva(reservaId, compradorId, requestId, eventoId, asientoId, zonaId,
                nuevoEstado, creadaEn, expiresAt, orden);
    }
}
