package ticketera.ordenes.adaptador.kafka;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.apache.avro.generic.GenericRecord;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra;
import ticketera.ordenes.dominio.EstadoOrden;

/**
 * EventosDeLaSaga traduce cada evento que escucha Órdenes a una reacción del orquestador. Los campos son los de los
 * esquemas de fase1/avro; nadie más consume estos tópicos para avanzar la compra (docs/catalogo-eventos.md).
 */
public class EventosDeLaSaga {

    /** TOPICOS son las respuestas que espera el orquestador: el resultado del cobro y el vencimiento de la reserva */
    public static final List<String> TOPICOS = List.of("pago-aprobado", "pago-rechazado", "reserva-expirada");

    private final Function<UUID, Optional<EstadoOrden>> alAprobarPago;
    private final BiFunction<UUID, String, Optional<EstadoOrden>> alRechazarPago;
    private final Function<UUID, Optional<EstadoOrden>> alExpirarReserva;

    /** EventosDeLaSaga recibe las tres reacciones del orquestador */
    public EventosDeLaSaga(Function<UUID, Optional<EstadoOrden>> alAprobarPago,
            BiFunction<UUID, String, Optional<EstadoOrden>> alRechazarPago,
            Function<UUID, Optional<EstadoOrden>> alExpirarReserva) {
        this.alAprobarPago = alAprobarPago;
        this.alRechazarPago = alRechazarPago;
        this.alExpirarReserva = alExpirarReserva;
    }

    /** de conecta los eventos con el orquestador de compras */
    public static EventosDeLaSaga de(OrquestadorDeCompra saga) {
        return new EventosDeLaSaga(saga::alAprobarPago, saga::alRechazarPago, saga::alExpirarReserva);
    }

    /** atender aplica el evento y devuelve el estado en que quedó la orden, o vacío si el evento no tiene orden */
    public Optional<EstadoOrden> atender(String topico, GenericRecord valor) {
        return switch (topico) {
            case "pago-aprobado" -> alAprobarPago.apply(uuid(valor, "ordenId"));
            case "pago-rechazado" -> alRechazarPago.apply(uuid(valor, "ordenId"), texto(valor, "motivo"));
            case "reserva-expirada" -> alExpirarReserva.apply(uuid(valor, "reservaId"));
            default -> throw new IllegalArgumentException("Órdenes no atiende el tópico " + topico);
        };
    }

    /** texto lee un campo string o enum de Avro, que llega como Utf8 o EnumSymbol */
    private static String texto(GenericRecord valor, String campo) {
        Object dato = valor.get(campo);
        if (dato == null) {
            throw new IllegalArgumentException("el evento no trae " + campo);
        }
        return dato.toString();
    }

    private static UUID uuid(GenericRecord valor, String campo) {
        return UUID.fromString(texto(valor, campo));
    }
}
