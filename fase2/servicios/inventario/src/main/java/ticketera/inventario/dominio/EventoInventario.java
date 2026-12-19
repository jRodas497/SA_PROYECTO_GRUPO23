package ticketera.inventario.dominio;

import java.time.Instant;
import java.util.UUID;

/** Eventos de dominio que publica Inventario mediante la Outbox. La clave Kafka propuesta es reservaId. */
public sealed interface EventoInventario permits ReservaCreada, ReservaExpirada {

    UUID reservaId();

    Instant ocurridoEn();
}
