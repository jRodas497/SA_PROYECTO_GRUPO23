package ticketera.inventario.aplicacion;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.dominio.Reserva;

/** ReservasConGancho delega en otro repositorio y deja que la prueba intervenga en los dos pasos de la expiración */
public class ReservasConGancho implements RepositorioReservas {

    private final RepositorioReservas reservas;

    /** antesDeExpirar recibe cada reserva justo antes de intentar expirarla, y puede fallar */
    public Consumer<UUID> antesDeExpirar = reservaId -> {
    };

    /** despuesDeBuscarVencidas corre con el lote ya leído, antes de entregarlo */
    public Runnable despuesDeBuscarVencidas = () -> {
    };

    /** ocultas filtra del lote las reservas que la prueba quiera dejar fuera de un ciclo */
    public Predicate<UUID> ocultas = reservaId -> false;

    /** ReservasConGancho recibe el repositorio real */
    public ReservasConGancho(RepositorioReservas reservas) {
        this.reservas = reservas;
    }

    @Override
    public void insertar(Reserva reserva) {
        reservas.insertar(reserva);
    }

    @Override
    public Optional<Reserva> buscar(UUID reservaId) {
        return reservas.buscar(reservaId);
    }

    @Override
    public Optional<Reserva> buscarPorSolicitud(String compradorId, String requestId) {
        return reservas.buscarPorSolicitud(compradorId, requestId);
    }

    @Override
    public boolean confirmarSiVigente(UUID reservaId, UUID ordenId, Instant ahora) {
        return reservas.confirmarSiVigente(reservaId, ordenId, ahora);
    }

    @Override
    public boolean liberarSiActiva(UUID reservaId, Instant ahora) {
        return reservas.liberarSiActiva(reservaId, ahora);
    }

    @Override
    public boolean expirarSiVencida(UUID reservaId, Instant ahora) {
        antesDeExpirar.accept(reservaId);
        return reservas.expirarSiVencida(reservaId, ahora);
    }

    @Override
    public List<UUID> vencidas(Instant ahora, int limite) {
        List<UUID> lote = reservas.vencidas(ahora, limite).stream().filter(ocultas.negate()).toList();
        despuesDeBuscarVencidas.run();
        return lote;
    }
}
