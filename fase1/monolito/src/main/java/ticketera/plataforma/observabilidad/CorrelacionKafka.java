package ticketera.plataforma.observabilidad;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * Pasa el id de correlación por los headers de Kafka. El publicador de la Outbox usa {@link #escribir} con la columna
 * correlation_id; cada consumidor envuelve su trabajo con {@link #abrir}.
 */
public final class CorrelacionKafka {

    private CorrelacionKafka() {
    }

    /** escribir reemplaza el header del mensaje por el id indicado, o por uno nuevo si no es aceptable */
    public static void escribir(Headers headers, String id) {
        headers.remove(Correlacion.CABECERA);
        headers.add(Correlacion.CABECERA, Correlacion.normalizar(id).getBytes(StandardCharsets.UTF_8));
    }

    /** leer devuelve el id del mensaje; si falta o no es aceptable, devuelve uno nuevo */
    public static String leer(Headers headers) {
        Header header = headers.lastHeader(Correlacion.CABECERA);
        String valor = header == null || header.value() == null
                ? null : new String(header.value(), StandardCharsets.UTF_8);
        return Correlacion.normalizar(valor);
    }

    /** abrir fija en el hilo el id del mensaje que se va a consumir */
    public static Correlacion.Ambito abrir(Headers headers) {
        return Correlacion.abrir(leer(headers));
    }
}
