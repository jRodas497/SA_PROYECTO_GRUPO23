package ticketera.plataforma.idempotencia;

/** Otro consumidor tiene el evento reclamado y no ha terminado; hay que reintentar más tarde */
public class EventoEnProcesoException extends RuntimeException {

    public EventoEnProcesoException(String consumidor, String eventId) {
        super("el evento " + eventId + " ya se está procesando para " + consumidor);
    }
}
