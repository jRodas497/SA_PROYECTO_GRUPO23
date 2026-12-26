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
    private final Supplier<String> trazaActual;

    /** @param correlacionActual id de correlación del flujo en curso. Si no hay, se genera uno. */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual) {
        this(jdbc, correlacionActual, () -> null);
    }

    /** OutboxJdbc recibe además el traceparent W3C del span en curso, que se guarda aparte en ordenes.outbox_trazas */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual, Supplier<String> trazaActual) {
        this.jdbc = jdbc;
        this.correlacionActual = correlacionActual;
        this.trazaActual = trazaActual;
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
        guardarTraza(eventId);
    }

    /** guardarTraza anota el traceparent del evento en ordenes.outbox_trazas, sin tocar las columnas de la outbox */
    private void guardarTraza(UUID eventId) {
        String traza = trazaActual.get();
        if (traza == null || traza.isBlank()) {
            return;
        }
        jdbc.sql("INSERT INTO ordenes.outbox_trazas (evento_id, traceparent) VALUES (?, ?)")
                .params(eventId, traza)
                .update();
    }
}
