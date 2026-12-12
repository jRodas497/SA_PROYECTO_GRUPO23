package ticketera.plataforma.outbox;

import org.apache.avro.generic.GenericRecord;

/** ProductorDeEventos envía un evento y no regresa hasta que el broker lo confirma */
public interface ProductorDeEventos extends AutoCloseable {

    /** Confirmacion es el lugar del tópico donde el broker guardó el mensaje */
    record Confirmacion(int particion, long offset) {
    }

    /** enviar publica el registro con la clave y la correlación de su fila y devuelve dónde quedó, o falla con FalloDeEnvio */
    Confirmacion enviar(EventoPendiente evento, GenericRecord registro, String correlacion);

    /** close vacía lo pendiente y libera los recursos */
    @Override
    void close();
}
