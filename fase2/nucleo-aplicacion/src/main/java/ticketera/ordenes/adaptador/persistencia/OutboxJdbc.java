package ticketera.ordenes.adaptador.persistencia;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.ordenes.aplicacion.puertos.PublicadorEventos;
import ticketera.ordenes.dominio.OrdenCreada;
import tools.jackson.databind.json.JsonMapper;

/**
 * Escribe OrdenCreada en ordenes.outbox, en la transacción en curso. El payload lleva los campos de
 * avro/OrdenCreada.avsc en camelCase, con la hora en milisegundos UTC; el publicador de Plataforma lo serializa
 * a Avro. El tópico es el de fase1/infra/kafka/topicos.txt.
 */
public class OutboxJdbc implements PublicadorEventos {

    public static final String TOPICO_ORDEN_CREADA = "orden-creada";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final Supplier<String> correlacionActual;

    /** @param correlacionActual id de correlación del flujo en curso. Si no hay, se genera uno. */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual) {
        this.jdbc = jdbc;
        this.correlacionActual = correlacionActual;
    }

    @Override
    public void registrar(OrdenCreada evento) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId.toString());
        payload.put("occurredAt", evento.ocurridoEn().toEpochMilli());
        payload.put("reservaId", evento.reservaId().toString());
        payload.put("ordenId", evento.ordenId().toString());
        payload.put("eventoId", evento.eventoId());
        payload.put("asientoId", evento.asientoId());
        payload.put("compradorId", evento.compradorId());
        payload.put("montoCentavos", evento.total().centavos());
        payload.put("moneda", evento.total().moneda());

        String correlacion = correlacionActual.get();
        jdbc.sql("INSERT INTO ordenes.outbox (id, tipo_evento, topico, clave, payload, correlation_id)"
                + " VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)")
                .params(eventId, "OrdenCreada", TOPICO_ORDEN_CREADA, evento.reservaId().toString(),
                        JSON.writeValueAsString(payload),
                        correlacion == null || correlacion.isBlank() ? UUID.randomUUID().toString() : correlacion)
                .update();
    }
}
