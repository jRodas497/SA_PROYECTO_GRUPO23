package ticketera.ordenes.adaptador.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.dominio.EstadoOrden;

/** EventosDeLaSagaTest verifica que cada evento Avro llega a la reacción correcta del orquestador */
class EventosDeLaSagaTest {

    private final List<String> llamadas = new ArrayList<>();
    private final EventosDeLaSaga eventos = new EventosDeLaSaga(
            orden -> { llamadas.add("aprobado " + orden); return Optional.of(EstadoOrden.COMPLETADA); },
            (orden, motivo) -> { llamadas.add("rechazado " + orden + " " + motivo); return Optional.of(EstadoOrden.RECHAZADA); },
            reserva -> { llamadas.add("expirada " + reserva); return Optional.empty(); });

    /** registro arma un registro con el esquema real de fase1/avro, como lo deja el publicador de la Outbox */
    static GenericRecord registro(String evento, UUID ordenId, UUID reservaId) {
        Schema esquema = esquema(evento);
        GenericRecord r = new GenericData.Record(esquema);
        r.put("eventId", UUID.randomUUID().toString());
        r.put("occurredAt", 1_797_000_000_000L);
        r.put("reservaId", reservaId.toString());
        switch (evento) {
            case "PagoAprobado" -> {
                r.put("ordenId", ordenId.toString());
                r.put("pagoId", UUID.randomUUID().toString());
                r.put("montoCentavos", 80_000L);
                r.put("moneda", "GTQ");
            }
            case "PagoRechazado" -> {
                r.put("ordenId", ordenId.toString());
                r.put("pagoId", UUID.randomUUID().toString());
                r.put("motivo", new GenericData.EnumSymbol(esquema.getField("motivo").schema(), "FONDOS_INSUFICIENTES"));
            }
            case "ReservaExpirada" -> {
                r.put("eventoId", "evento-1");
                r.put("asientoId", "A-1-1");
                r.put("compradorId", "comprador-1");
            }
            default -> throw new IllegalArgumentException(evento);
        }
        return r;
    }

    static Schema esquema(String evento) {
        try (InputStream avsc = EventosDeLaSagaTest.class.getResourceAsStream("/avro/" + evento + ".avsc")) {
            return new Schema.Parser().parse(avsc);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** pagoAprobadoAvanzaLaOrdenDelEvento verifica el campo ordenId del esquema PagoAprobado */
    @Test
    void pagoAprobadoAvanzaLaOrdenDelEvento() {
        UUID orden = UUID.randomUUID();

        assertEquals(Optional.of(EstadoOrden.COMPLETADA),
                eventos.atender("pago-aprobado", registro("PagoAprobado", orden, UUID.randomUUID())));

        assertEquals(List.of("aprobado " + orden), llamadas);
    }

    /** pagoRechazadoLlevaElMotivoDelEnum verifica que el motivo Avro llega como texto */
    @Test
    void pagoRechazadoLlevaElMotivoDelEnum() {
        UUID orden = UUID.randomUUID();

        eventos.atender("pago-rechazado", registro("PagoRechazado", orden, UUID.randomUUID()));

        assertEquals(List.of("rechazado " + orden + " FONDOS_INSUFICIENTES"), llamadas);
    }

    /** reservaExpiradaBuscaLaOrdenPorReserva verifica que ReservaExpirada no trae ordenId y se usa reservaId */
    @Test
    void reservaExpiradaBuscaLaOrdenPorReserva() {
        UUID reserva = UUID.randomUUID();

        assertEquals(Optional.empty(), eventos.atender("reserva-expirada", registro("ReservaExpirada", null, reserva)));

        assertEquals(List.of("expirada " + reserva), llamadas);
    }

    /** unTopicoDesconocidoEsUnError verifica que no se confirma algo que nadie atendió */
    @Test
    void unTopicoDesconocidoEsUnError() {
        GenericRecord registro = registro("PagoAprobado", UUID.randomUUID(), UUID.randomUUID());

        assertThrows(IllegalArgumentException.class, () -> eventos.atender("orden-creada", registro));
    }

    /** losTopicosSonLosDelCatalogoDeEventos verifica la suscripción contra docs/catalogo-eventos.md */
    @Test
    void losTopicosSonLosDelCatalogoDeEventos() {
        assertEquals(List.of("pago-aprobado", "pago-rechazado", "reserva-expirada"), EventosDeLaSaga.TOPICOS);
    }
}
