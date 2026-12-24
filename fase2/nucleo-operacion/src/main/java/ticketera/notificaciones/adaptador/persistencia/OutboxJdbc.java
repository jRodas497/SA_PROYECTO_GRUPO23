package ticketera.notificaciones.adaptador.persistencia;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.notificaciones.aplicacion.puertos.PublicadorEventos;
import ticketera.notificaciones.dominio.BoletoEmitido;
import tools.jackson.databind.json.JsonMapper;

/**
 * Escribe BoletoEmitido en notificaciones.outbox, en la transacción en curso. La tabla tiene las mismas columnas que
 * las Outbox de los demás módulos, para que un solo relay las publique. El payload sigue avro/BoletoEmitido.avsc.
 */
public class OutboxJdbc implements PublicadorEventos {

    public static final String TOPICO_BOLETO_EMITIDO = "boleto-emitido";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final Supplier<String> correlacionActual;
    private final Supplier<String> trazaActual;

    /** @param correlacionActual id de correlación del flujo en curso; si no hay, se genera uno */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual) {
        this(jdbc, correlacionActual, () -> null);
    }

    /** OutboxJdbc recibe además el traceparent W3C del span en curso, que se guarda aparte en notificaciones.outbox_trazas */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual, Supplier<String> trazaActual) {
        this.jdbc = jdbc;
        this.correlacionActual = correlacionActual;
        this.trazaActual = trazaActual;
    }

    @Override
    public void registrar(BoletoEmitido evento) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId.toString());
        payload.put("occurredAt", evento.ocurridoEn().toEpochMilli());
        payload.put("reservaId", evento.reservaId().toString());
        payload.put("ordenId", evento.ordenId().toString());
        payload.put("boletoId", evento.boletoId().toString());
        payload.put("eventoId", evento.eventoId());
        payload.put("asientoId", evento.asientoId());
        payload.put("compradorId", evento.compradorId());
        String correlacion = correlacionActual.get();
        jdbc.sql("INSERT INTO notificaciones.outbox (id, tipo_evento, topico, clave, payload, correlation_id)"
                + " VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)")
                .params(eventId, BoletoEmitido.class.getSimpleName(), TOPICO_BOLETO_EMITIDO,
                        evento.reservaId().toString(), JSON.writeValueAsString(payload),
                        correlacion == null || correlacion.isBlank() ? UUID.randomUUID().toString() : correlacion)
                .update();
        guardarTraza(eventId);
    }

    /** guardarTraza anota el traceparent del evento en notificaciones.outbox_trazas, sin tocar las columnas de la outbox */
    private void guardarTraza(UUID eventId) {
        String traza = trazaActual.get();
        if (traza == null || traza.isBlank()) {
            return;
        }
        jdbc.sql("INSERT INTO notificaciones.outbox_trazas (evento_id, traceparent) VALUES (?, ?)")
                .params(eventId, traza)
                .update();
    }
}
