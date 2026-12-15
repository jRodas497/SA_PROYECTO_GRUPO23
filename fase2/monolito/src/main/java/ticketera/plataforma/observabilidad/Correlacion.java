package ticketera.plataforma.observabilidad;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * Id de correlación del flujo en curso. Vive en el MDC del hilo, así que aparece solo en cada línea de registro.
 * Si el trabajo pasa a otro hilo, hay que leerlo antes y volver a abrirlo allá con {@link #abrir}.
 */
public final class Correlacion {

    /** CABECERA es el nombre con el que viaja, tanto en la metadata gRPC como en los headers de Kafka */
    public static final String CABECERA = "x-correlation-id";

    /** CLAVE es el nombre del campo en los registros JSON */
    public static final String CLAVE = "correlationId";

    /** ACEPTADO limita el largo y los caracteres; así un cliente no puede colar un JWT ni saltos de línea en los registros */
    private static final Pattern ACEPTADO = Pattern.compile("[A-Za-z0-9_:-]{1,64}");

    private Correlacion() {
    }

    /** actual devuelve el id del hilo, o null si no hay un flujo abierto */
    public static String actual() {
        return MDC.get(CLAVE);
    }

    /** normalizar devuelve el id recibido si es aceptable y uno nuevo en caso contrario */
    public static String normalizar(String recibido) {
        return recibido != null && ACEPTADO.matcher(recibido).matches() ? recibido : UUID.randomUUID().toString();
    }

    /** abrir fija el id en el hilo y devuelve un ámbito que restaura el anterior al cerrarse */
    public static Ambito abrir(String id) {
        String anterior = MDC.get(CLAVE);
        MDC.put(CLAVE, id);
        return () -> {
            if (anterior == null) {
                MDC.remove(CLAVE);
            } else {
                MDC.put(CLAVE, anterior);
            }
        };
    }

    /** Ambito es un cierre sin excepciones comprobadas, para usarlo en try-with-resources */
    public interface Ambito extends AutoCloseable {
        @Override
        void close();
    }
}
