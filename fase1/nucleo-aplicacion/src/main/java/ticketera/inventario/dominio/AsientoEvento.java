package ticketera.inventario.dominio;

import static ticketera.inventario.dominio.ErrorInventario.requerido;

import java.util.Objects;
import java.util.UUID;
import ticketera.inventario.dominio.ErrorInventario.Motivo;

/**
 * Un asiento físico en una ocurrencia de un evento: la unidad que se vende es (eventoId, asientoId).
 * Inventario guarda una copia de zona, sección, fila y número para responder la disponibilidad sin leer Catálogo.
 *
 * <p>Invariante: el asiento apunta a una reserva si y solo si no está DISPONIBLE.
 */
public record AsientoEvento(
        String eventoId,
        String asientoId,
        String zonaId,
        String seccion,
        String fila,
        int numero,
        EstadoAsiento estado,
        UUID reservaId) {

    public AsientoEvento {
        requerido(eventoId, "eventoId");
        requerido(asientoId, "asientoId");
        requerido(zonaId, "zonaId");
        requerido(seccion, "seccion");
        requerido(fila, "fila");
        requerido(estado, "estado");
        if (numero <= 0) {
            throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO, "numero debe ser positivo");
        }
        if ((estado == EstadoAsiento.DISPONIBLE) != (reservaId == null)) {
            throw new ErrorInventario(Motivo.TRANSICION_INVALIDA,
                    "un asiento " + estado + " no puede tener reservaId=" + reservaId);
        }
    }

    public static AsientoEvento disponible(
            String eventoId, String asientoId, String zonaId, String seccion, String fila, int numero) {
        return new AsientoEvento(eventoId, asientoId, zonaId, seccion, fila, numero, EstadoAsiento.DISPONIBLE, null);
    }

    public boolean apuntaA(UUID reserva) {
        return Objects.equals(reservaId, reserva);
    }

    /** DISPONIBLE → RESERVADO. Cualquier otro estado es un conflicto de negocio. */
    public AsientoEvento reservar(UUID reserva) {
        requerido(reserva, "reservaId");
        if (estado != EstadoAsiento.DISPONIBLE) {
            throw new ErrorInventario(Motivo.ASIENTO_NO_DISPONIBLE,
                    "el asiento " + asientoId + " del evento " + eventoId + " está " + estado);
        }
        return con(EstadoAsiento.RESERVADO, reserva);
    }

    /** RESERVADO por esta reserva → VENDIDO. Repetirlo no cambia nada. */
    public AsientoEvento vender(UUID reserva) {
        if (estado == EstadoAsiento.VENDIDO && apuntaA(reserva)) {
            return this;
        }
        if (estado != EstadoAsiento.RESERVADO || !apuntaA(reserva)) {
            throw new ErrorInventario(Motivo.TRANSICION_INVALIDA,
                    "el asiento " + asientoId + " no está reservado por " + reserva);
        }
        return con(EstadoAsiento.VENDIDO, reserva);
    }

    /**
     * RESERVADO por esta reserva → DISPONIBLE. Si el asiento ya es de otra reserva, está libre o está vendido,
     * no cambia: así una expiración o compensación atrasada nunca libera la reserva de otro comprador.
     */
    public AsientoEvento liberar(UUID reserva) {
        if (estado == EstadoAsiento.RESERVADO && apuntaA(reserva)) {
            return con(EstadoAsiento.DISPONIBLE, null);
        }
        return this;
    }

    private AsientoEvento con(EstadoAsiento nuevoEstado, UUID nuevaReserva) {
        return new AsientoEvento(eventoId, asientoId, zonaId, seccion, fila, numero, nuevoEstado, nuevaReserva);
    }
}
