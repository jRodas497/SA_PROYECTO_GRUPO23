package ticketera.pagos.adaptador.persistencia;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.pagos.aplicacion.puertos.PublicadorEventos;
import ticketera.pagos.dominio.EventoPagos;
import ticketera.pagos.dominio.PagoAprobado;
import ticketera.pagos.dominio.PagoRechazado;
import tools.jackson.databind.json.JsonMapper;

/**
 * Escribe PagoAprobado y PagoRechazado en pagos.outbox, en la transacción en curso. El payload lleva los campos de
 * su .avsc en camelCase, con la hora en milisegundos UTC y el motivo como texto del enum; el publicador de
 * Plataforma lo serializa a Avro. Los tópicos son los de fase1/infra/kafka/topicos.txt.
 */
public class OutboxJdbc implements PublicadorEventos {

    public static final String TOPICO_PAGO_APROBADO = "pago-aprobado";
    public static final String TOPICO_PAGO_RECHAZADO = "pago-rechazado";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final Supplier<String> correlacionActual;
    private final Supplier<String> trazaActual;

    /** @param correlacionActual id de correlación del flujo en curso. Si no hay, se genera uno. */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual) {
        this(jdbc, correlacionActual, () -> null);
    }

    /** OutboxJdbc recibe además el traceparent W3C del span en curso, que se guarda aparte en pagos.outbox_trazas */
    public OutboxJdbc(JdbcClient jdbc, Supplier<String> correlacionActual, Supplier<String> trazaActual) {
        this.jdbc = jdbc;
        this.correlacionActual = correlacionActual;
        this.trazaActual = trazaActual;
    }

    @Override
    public void registrar(EventoPagos evento) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId.toString());
        payload.put("occurredAt", evento.ocurridoEn().toEpochMilli());
        payload.put("reservaId", evento.reservaId().toString());
        payload.put("ordenId", evento.ordenId().toString());
        payload.put("pagoId", evento.pagoId().toString());
        String topico = switch (evento) {
            case PagoAprobado a -> {
                payload.put("montoCentavos", a.montoCentavos());
                payload.put("moneda", a.moneda());
                yield TOPICO_PAGO_APROBADO;
            }
            case PagoRechazado r -> {
                payload.put("motivo", r.motivo().name());
                yield TOPICO_PAGO_RECHAZADO;
            }
        };

        String correlacion = correlacionActual.get();
        jdbc.sql("INSERT INTO pagos.outbox (id, tipo_evento, topico, clave, payload, correlation_id)"
                + " VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)")
                .params(eventId, evento.getClass().getSimpleName(), topico, evento.reservaId().toString(),
                        JSON.writeValueAsString(payload),
                        correlacion == null || correlacion.isBlank() ? UUID.randomUUID().toString() : correlacion)
                .update();
        guardarTraza(eventId);
    }

    /** guardarTraza anota el traceparent del evento en pagos.outbox_trazas, sin tocar las columnas de la outbox */
    private void guardarTraza(UUID eventId) {
        String traza = trazaActual.get();
        if (traza == null || traza.isBlank()) {
            return;
        }
        jdbc.sql("INSERT INTO pagos.outbox_trazas (evento_id, traceparent) VALUES (?, ?)")
                .params(eventId, traza)
                .update();
    }
}
