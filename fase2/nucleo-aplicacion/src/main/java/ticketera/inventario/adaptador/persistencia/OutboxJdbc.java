package ticketera.inventario.adaptador.persistencia;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.dominio.EventoInventario;
import ticketera.inventario.dominio.ReservaCreada;
import ticketera.inventario.dominio.ReservaExpirada;

/**
 * Escribe los eventos de Inventario en inventario.outbox, en la transacción en curso. El payload es el registro
 * lógico en camelCase con las horas en milisegundos UTC (timestamp-millis de Avro); el relay lo serializa a Avro.
 * Los tópicos son los de fase1/infra/kafka/topicos.txt.
 */
public class OutboxJdbc implements PublicadorEventos {

    public static final String TOPICO_RESERVA_CREADA = "reserva-creada";
    public static final String TOPICO_RESERVA_EXPIRADA = "reserva-expirada";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final Supplier<String> correlacionActual;
    private final Supplier<String> trazaActual;

    /** OutboxJdbc recibe el cliente JDBC y el id de correlación del flujo en curso; si no hay, se genera uno */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual) {
        this(jdbc, correlacionActual, () -> null);
    }

    /** OutboxJdbc recibe además el traceparent W3C del span en curso, que se guarda aparte en inventario.outbox_trazas */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual, Supplier<String> trazaActual) {
        this.jdbc = jdbc;
        this.correlacionActual = correlacionActual;
        this.trazaActual = trazaActual;
    }

    public OutboxJdbc(JdbcClient jdbc) {
        this(jdbc, () -> null);
    }

    @Override
    public void registrar(EventoInventario evento) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId.toString());
        payload.put("occurredAt", evento.ocurridoEn().toEpochMilli());
        payload.put("reservaId", evento.reservaId().toString());
        String topico = switch (evento) {
            case ReservaCreada c -> {
                payload.put("eventoId", c.eventoId());
                payload.put("asientoId", c.asientoId());
                payload.put("zonaId", c.zonaId());
                payload.put("compradorId", c.compradorId());
                payload.put("expiresAt", c.expiresAt().toEpochMilli());
                yield TOPICO_RESERVA_CREADA;
            }
            case ReservaExpirada x -> {
                payload.put("eventoId", x.eventoId());
                payload.put("asientoId", x.asientoId());
                payload.put("compradorId", x.compradorId());
                yield TOPICO_RESERVA_EXPIRADA;
            }
        };
        String correlacion = correlacionActual.get();
        jdbc.sql("INSERT INTO inventario.outbox (id, tipo_evento, topico, clave, payload, correlation_id)"
                + " VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)")
                .params(eventId, evento.getClass().getSimpleName(), topico, evento.reservaId().toString(),
                        JSON.writeValueAsString(payload),
                        correlacion == null || correlacion.isBlank() ? UUID.randomUUID().toString() : correlacion)
                .update();
        guardarTraza(eventId);
    }

    /** guardarTraza anota el traceparent del evento en inventario.outbox_trazas, sin tocar las columnas de la outbox */
    private void guardarTraza(UUID eventId) {
        String traza = trazaActual.get();
        if (traza == null || traza.isBlank()) {
            return;
        }
        jdbc.sql("INSERT INTO inventario.outbox_trazas (evento_id, traceparent) VALUES (?, ?)")
                .params(eventId, traza)
                .update();
    }
}
