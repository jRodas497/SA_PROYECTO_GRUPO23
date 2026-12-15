package ticketera.plataforma.outbox;

import java.util.List;
import java.util.UUID;

/** RepositorioDePendientes es lo que el publicador necesita de las tablas outbox */
public interface RepositorioDePendientes {

    /** esquemasConOutbox devuelve los esquemas que hoy tienen tabla outbox */
    List<String> esquemasConOutbox();

    /** resumir cuenta las filas pendientes de un esquema, sin las abandonadas por un error permanente */
    ResumenDePendientes resumir(String esquema, int maximoIntentos);

    /** enTransaccion ejecuta el trabajo en una transacción, que conserva los bloqueos hasta terminar */
    void enTransaccion(Runnable trabajo);

    /** bloquearPendientes toma las filas pendientes más antiguas que nadie más tiene bloqueadas */
    List<EventoPendiente> bloquearPendientes(String esquema, int lote, int maximoIntentos);

    /** marcarPublicado registra que el broker confirmó la fila */
    void marcarPublicado(String esquema, UUID id);

    /** marcarErrorTransitorio suma un intento y guarda el error de una fila que se seguirá reintentando */
    void marcarErrorTransitorio(String esquema, UUID id, String error);

    /** marcarErrorPermanente suma un intento, guarda el error como definitivo y devuelve los intentos acumulados */
    int marcarErrorPermanente(String esquema, UUID id, String error);
}
