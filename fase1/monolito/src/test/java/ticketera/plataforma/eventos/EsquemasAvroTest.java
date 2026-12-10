package ticketera.plataforma.eventos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.junit.jupiter.api.Test;

/** Los seis esquemas de fase1/avro se pueden leer y coinciden con lo que los módulos escriben en sus Outbox */
class EsquemasAvroTest {

    private static final List<String> EVENTOS = List.of(
            "ReservaCreada", "ReservaExpirada", "OrdenCreada", "PagoAprobado", "PagoRechazado", "BoletoEmitido");

    @Test
    void losSeisEsquemasSonValidosYLlevanLosCamposComunes() throws IOException {
        for (String evento : EVENTOS) {
            Schema esquema = leer(evento);
            assertEquals("ticketera.eventos.v1." + evento, esquema.getFullName());
            assertTrue(campos(esquema).containsAll(Set.of("eventId", "occurredAt", "reservaId")), evento);
        }
    }

    @Test
    void boletoEmitidoTieneLosCamposDeLaOutboxDeNotificacionesYNoElQr() throws IOException {
        Schema esquema = leer("BoletoEmitido");

        assertEquals(Set.of("eventId", "occurredAt", "reservaId", "ordenId", "boletoId", "eventoId", "asientoId",
                "compradorId"), campos(esquema));
        var registro = new GenericData.Record(esquema);
        esquema.getFields().forEach(campo -> registro.put(campo.name(),
                campo.name().equals("occurredAt") ? 1_700_000_000_000L : UUID.randomUUID().toString()));
        assertTrue(GenericData.get().validate(esquema, registro));
    }

    /** Los campos que escribe OutboxJdbc de Inventario (rama feature/inventario-nucleo) */
    @Test
    void losEsquemasDeInventarioCoincidenConSuOutbox() throws IOException {
        assertEquals(Set.of("eventId", "occurredAt", "reservaId", "eventoId", "asientoId", "zonaId", "compradorId",
                "expiresAt"), campos(leer("ReservaCreada")));
        assertEquals(Set.of("eventId", "occurredAt", "reservaId", "eventoId", "asientoId", "compradorId"),
                campos(leer("ReservaExpirada")));
    }

    private static Schema leer(String evento) throws IOException {
        return new Schema.Parser().parse(new File("../avro/" + evento + ".avsc"));
    }

    private static Set<String> campos(Schema esquema) {
        return esquema.getFields().stream().map(Schema.Field::name).collect(Collectors.toSet());
    }
}
