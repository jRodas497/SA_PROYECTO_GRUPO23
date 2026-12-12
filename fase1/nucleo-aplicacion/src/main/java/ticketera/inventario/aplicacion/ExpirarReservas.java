package ticketera.inventario.aplicacion;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.inventario.dominio.Reserva;
import ticketera.inventario.dominio.ReservaExpirada;

/**
 * Tarea periódica: vence las reservas ACTIVA cuyo expiresAt ya pasó. Una transacción por reserva, para que un
 * error en una no detenga a las demás. La programación (cada pocos segundos) la pone el esqueleto del monolito.
 */
public class ExpirarReservas {

    static final int LOTE = 100;

    private final RepositorioAsientos asientos;
    private final RepositorioReservas reservas;
    private final PublicadorEventos eventos;
    private final Transacciones transacciones;
    private final Clock reloj;

    public ExpirarReservas(RepositorioAsientos asientos, RepositorioReservas reservas, PublicadorEventos eventos,
            Transacciones transacciones, Clock reloj) {
        this.asientos = asientos;
        this.reservas = reservas;
        this.eventos = eventos;
        this.transacciones = transacciones;
        this.reloj = reloj;
    }

    /** Devuelve cuántas reservas expiró en esta pasada. */
    public int ejecutar() {
        Instant ahora = reloj.instant();
        int expiradas = 0;
        for (UUID reservaId : reservas.vencidas(ahora, LOTE)) {
            if (expirar(reservaId, ahora)) {
                expiradas++;
            }
        }
        return expiradas;
    }

    private boolean expirar(UUID reservaId, Instant ahora) {
        return transacciones.ejecutar(() -> {
            // Si una confirmación o una liberación ganó la carrera, la reserva ya no está ACTIVA y no se toca.
            if (!reservas.expirarSiVencida(reservaId, ahora)) {
                return false;
            }
            Reserva r = reservas.buscar(reservaId).orElseThrow();
            asientos.liberarSiReservadoPor(r.eventoId(), r.asientoId(), reservaId);
            eventos.registrar(ReservaExpirada.de(r, ahora));
            return true;
        });
    }
}
