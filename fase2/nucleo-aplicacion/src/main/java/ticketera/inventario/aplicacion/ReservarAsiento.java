package ticketera.inventario.aplicacion;

import static ticketera.inventario.dominio.ErrorInventario.requerido;

import java.time.Clock;
import java.util.UUID;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.inventario.dominio.Reserva;
import ticketera.inventario.dominio.ReservaCreada;

/**
 * Caso de uso del RPC ReservarAsiento. El compradorId viene del JWT (sub); el adaptador gRPC lo extrae.
 *
 * <p>En una sola transacción: actualización condicional del asiento, inserción de la reserva y registro de
 * ReservaCreada en la Outbox. Si 200 solicitudes compiten por el mismo asiento, la base de datos deja ganar a una.
 */
public class ReservarAsiento {

    public record Solicitud(String compradorId, String eventoId, String asientoId, String requestId) {
    }

    private final RepositorioAsientos asientos;
    private final RepositorioReservas reservas;
    private final PublicadorEventos eventos;
    private final Transacciones transacciones;
    private final Clock reloj;

    public ReservarAsiento(RepositorioAsientos asientos, RepositorioReservas reservas, PublicadorEventos eventos,
            Transacciones transacciones, Clock reloj) {
        this.asientos = asientos;
        this.reservas = reservas;
        this.eventos = eventos;
        this.transacciones = transacciones;
        this.reloj = reloj;
    }

    public Reserva ejecutar(Solicitud s) {
        requerido(s.compradorId(), "compradorId");
        requerido(s.eventoId(), "eventoId");
        requerido(s.asientoId(), "asientoId");
        requerido(s.requestId(), "requestId");

        return transacciones.ejecutar(() -> {
            var previa = reservas.buscarPorSolicitud(s.compradorId(), s.requestId());
            if (previa.isPresent()) {
                return mismaSolicitud(previa.get(), s);
            }
            var asiento = asientos.buscar(s.eventoId(), s.asientoId())
                    .orElseThrow(() -> new ErrorInventario(Motivo.NO_ENCONTRADO,
                            "el evento " + s.eventoId() + " no tiene el asiento " + s.asientoId()));
            Reserva reserva = Reserva.nueva(UUID.randomUUID(), s.compradorId(), s.requestId(),
                    s.eventoId(), s.asientoId(), asiento.zonaId(), reloj.instant());

            if (!asientos.reservarSiDisponible(s.eventoId(), s.asientoId(), reserva.reservaId())) {
                // Perdió la carrera. Si ganó un reintento simultáneo del mismo request, se devuelve esa reserva.
                return reservas.buscarPorSolicitud(s.compradorId(), s.requestId())
                        .map(r -> mismaSolicitud(r, s))
                        .orElseThrow(() -> new ErrorInventario(Motivo.ASIENTO_NO_DISPONIBLE,
                                "el asiento " + s.asientoId() + " del evento " + s.eventoId() + " no está disponible"));
            }
            reservas.insertar(reserva);
            eventos.registrar(ReservaCreada.de(reserva));
            return reserva;
        });
    }

    private static Reserva mismaSolicitud(Reserva previa, Solicitud s) {
        if (!previa.eventoId().equals(s.eventoId()) || !previa.asientoId().equals(s.asientoId())) {
            throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO,
                    "el requestId " + s.requestId() + " ya se usó para otro asiento");
        }
        return previa;
    }
}
