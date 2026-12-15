package ticketera.pagos.dominio;

import java.time.Instant;
import java.util.UUID;

/** Eventos de dominio de Pagos, que el orquestador de Órdenes consume. La clave Kafka es reservaId. */
public sealed interface EventoPagos permits PagoAprobado, PagoRechazado {

    UUID pagoId();

    UUID ordenId();

    UUID reservaId();

    Instant ocurridoEn();
}
