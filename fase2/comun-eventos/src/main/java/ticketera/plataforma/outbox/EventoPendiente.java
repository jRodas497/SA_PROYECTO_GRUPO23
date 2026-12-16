package ticketera.plataforma.outbox;

import java.util.UUID;

/** EventoPendiente es una fila de la Outbox que todavía no se publica */
public record EventoPendiente(
        UUID id,
        String tipoEvento,
        String topico,
        String clave,
        String contenido,
        String correlacion) {
}
