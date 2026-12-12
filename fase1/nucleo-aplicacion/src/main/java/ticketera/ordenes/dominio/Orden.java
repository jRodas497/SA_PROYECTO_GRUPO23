package ticketera.ordenes.dominio;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import java.time.Instant;
import java.util.UUID;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;

/**
 * Orden de compra de un asiento ya reservado. Hay una sola orden por reserva: CrearOrden no vuelve a reservar.
 *
 * <p>Invariante: tiene boletoId si y solo si está COMPLETADA.
 */
public record Orden(
        UUID ordenId,
        UUID reservaId,
        String compradorId,
        String claveIdempotencia,
        String eventoId,
        String asientoId,
        Dinero total,
        EstadoOrden estado,
        Instant reservaExpiraEn,
        Instant creadaEn,
        String boletoId) {

    public Orden {
        requerido(ordenId, "ordenId");
        requerido(reservaId, "reservaId");
        requerido(compradorId, "compradorId");
        requerido(claveIdempotencia, "claveIdempotencia");
        requerido(eventoId, "eventoId");
        requerido(asientoId, "asientoId");
        requerido(total, "total");
        requerido(estado, "estado");
        requerido(reservaExpiraEn, "reservaExpiraEn");
        requerido(creadaEn, "creadaEn");
        if ((estado == EstadoOrden.COMPLETADA) != (boletoId != null)) {
            throw new ErrorOrdenes(Motivo.TRANSICION_INVALIDA,
                    "una orden " + estado + " no puede tener boletoId=" + boletoId);
        }
    }

    /** Orden PENDIENTE_PAGO de la reserva; guarda cuándo vence la reserva para detectar el pago tardío. */
    public static Orden nueva(UUID ordenId, UUID reservaId, String compradorId, String claveIdempotencia,
            String eventoId, String asientoId, Dinero total, Instant reservaExpiraEn, Instant ahora) {
        return new Orden(ordenId, reservaId, compradorId, claveIdempotencia, eventoId, asientoId, total,
                EstadoOrden.PENDIENTE_PAGO, reservaExpiraEn, ahora, null);
    }

    /** La misma orden en el paso siguiente de la Saga; lanza TRANSICION_INVALIDA si ese paso no existe. */
    public Orden pasarA(EstadoOrden destino) {
        estado.validarPasoA(destino);
        return new Orden(ordenId, reservaId, compradorId, claveIdempotencia, eventoId, asientoId, total, destino,
                reservaExpiraEn, creadaEn, null);
    }

    /** La orden COMPLETADA con su boleto; solo desde PENDIENTE_BOLETO. */
    public Orden completar(String boleto) {
        estado.validarPasoA(EstadoOrden.COMPLETADA);
        return new Orden(ordenId, reservaId, compradorId, claveIdempotencia, eventoId, asientoId, total,
                EstadoOrden.COMPLETADA, reservaExpiraEn, creadaEn, requerido(boleto, "boletoId"));
    }

    public boolean perteneceA(String comprador) {
        return compradorId.equals(comprador);
    }
}
