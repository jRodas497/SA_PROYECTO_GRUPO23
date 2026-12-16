package ticketera.inventario.aplicacion;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.inventario.dominio.Reserva;
import ticketera.inventario.dominio.ReservaExpirada;

/**
 * Tarea periódica: vence las reservas ACTIVA cuyo expiresAt ya pasó. Una transacción por reserva, para que un
 * error en una no detenga a las demás. La programación (cada pocos segundos) la pone la tarea programada del servicio.
 */
public class ExpirarReservas {

    static final int LOTE = 100;

    /** LOG registra cada reserva que no se pudo expirar y avisa cuando se repite */
    private static final Logger LOG = LoggerFactory.getLogger(ExpirarReservas.class);

    /** fallasSeguidas cuenta, por reserva, los ciclos consecutivos en los que no se pudo expirar */
    private final Map<UUID, Integer> fallasSeguidas = new ConcurrentHashMap<>();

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
        List<UUID> lote = reservas.vencidas(ahora, LOTE);
        fallasSeguidas.keySet().retainAll(new HashSet<>(lote));
        int expiradas = 0;
        for (UUID reservaId : lote) {
            try {
                if (expirar(reservaId, ahora)) {
                    expiradas++;
                }
                fallasSeguidas.remove(reservaId);
            } catch (RuntimeException falla) {
                registrarFalla(reservaId, falla);
            }
        }
        return expiradas;
    }

    /** reservasConFallas devuelve cuántas reservas tienen fallas sin resolver, para comprobar que la cuenta no crece */
    int reservasConFallas() {
        return fallasSeguidas.size();
    }

    /** registrarFalla escribe el error de la reserva y, desde el segundo ciclo seguido, un aviso */
    private void registrarFalla(UUID reservaId, RuntimeException falla) {
        int seguidas = fallasSeguidas.merge(reservaId, 1, Integer::sum);
        LOG.error("No se pudo expirar la reserva {}", reservaId, falla);
        if (seguidas > 1) {
            LOG.warn("La reserva {} lleva {} ciclos seguidos sin poder expirar", reservaId, seguidas);
        }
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
