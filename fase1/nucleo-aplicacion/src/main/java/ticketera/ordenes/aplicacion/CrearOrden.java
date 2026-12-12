package ticketera.ordenes.aplicacion;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.PreciosDeCatalogo;
import ticketera.ordenes.aplicacion.puertos.PublicadorEventos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.ReservaVigente;
import ticketera.ordenes.aplicacion.puertos.Transacciones;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.Orden;
import ticketera.ordenes.dominio.OrdenCreada;

/**
 * Crea la orden de una reserva vigente del comprador, sin volver a reservar.
 *
 * <p>Es idempotente por reserva: si la reserva ya tiene orden, devuelve esa misma, aunque la reserva ya no esté
 * vigente o la clave sea otra. La orden y OrdenCreada (la solicitud de pago) se guardan en la misma transacción.
 */
public class CrearOrden {

    public record Solicitud(UUID reservaId, String claveIdempotencia, String compradorId) {
    }

    private final ReservasDeInventario reservas;
    private final PreciosDeCatalogo precios;
    private final RepositorioOrdenes ordenes;
    private final PublicadorEventos publicador;
    private final Transacciones transacciones;
    private final Clock reloj;

    public CrearOrden(ReservasDeInventario reservas, PreciosDeCatalogo precios, RepositorioOrdenes ordenes,
            PublicadorEventos publicador, Transacciones transacciones, Clock reloj) {
        this.reservas = reservas;
        this.precios = precios;
        this.ordenes = ordenes;
        this.publicador = publicador;
        this.transacciones = transacciones;
        this.reloj = reloj;
    }

    public Orden ejecutar(Solicitud solicitud) {
        UUID reservaId = requerido(solicitud.reservaId(), "reservaId");
        String clave = requerido(solicitud.claveIdempotencia(), "claveIdempotencia");
        String compradorId = requerido(solicitud.compradorId(), "compradorId");

        Optional<Orden> existente = ordenes.buscarPorReserva(reservaId);
        if (existente.isPresent()) {
            return delComprador(existente, reservaId, compradorId);
        }

        ReservaVigente reserva = reservas.obtenerVigente(reservaId, compradorId);
        Dinero total = precios.precio(reserva.eventoId(), reserva.zonaId())
                .orElseThrow(() -> new IllegalStateException("Catálogo no tiene precio para la zona "
                        + reserva.zonaId() + " del evento " + reserva.eventoId()));
        Orden nueva = Orden.nueva(UUID.randomUUID(), reservaId, compradorId, clave, reserva.eventoId(),
                reserva.asientoId(), total, reserva.expiresAt(), reloj.instant());

        return transacciones.ejecutar(() -> {
            if (ordenes.insertarSiNoExiste(nueva)) {
                publicador.registrar(OrdenCreada.de(nueva));
                return nueva;
            }
            return delComprador(ordenes.buscarPorReserva(reservaId), reservaId, compradorId);
        });
    }

    /** La orden de la reserva, solo si es del comprador: una orden ajena se responde como inexistente. */
    private static Orden delComprador(Optional<Orden> orden, UUID reservaId, String compradorId) {
        return orden.filter(o -> o.perteneceA(compradorId))
                .orElseThrow(() -> new ErrorOrdenes(Motivo.NO_ENCONTRADO, "no existe la reserva " + reservaId));
    }
}
