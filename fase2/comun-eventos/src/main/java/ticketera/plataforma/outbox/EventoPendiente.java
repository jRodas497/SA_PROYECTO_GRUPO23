package ticketera.plataforma.outbox;

import java.util.UUID;

/** EventoPendiente es una fila de la Outbox que todavía no se publica, con el traceparent de la operación que la dejó */
public record EventoPendiente(
        UUID id,
        String tipoEvento,
        String topico,
        String clave,
        String contenido,
        String correlacion,
        String traza) {

    /** EventoPendiente arma una fila sin traza de origen */
    public EventoPendiente(UUID id, String tipoEvento, String topico, String clave, String contenido,
            String correlacion) {
        this(id, tipoEvento, topico, clave, contenido, correlacion, null);
    }
}
