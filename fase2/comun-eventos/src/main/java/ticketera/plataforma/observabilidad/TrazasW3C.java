package ticketera.plataforma.observabilidad;

import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * TrazasW3C pasa el contexto de traza en formato W3C traceparent por la Outbox y por los headers de Kafka. Convive con el
 * id de correlación, que sigue viajando aparte en x-correlation-id. Sin span válido no escribe nada y al leer un valor
 * ausente o mal formado devuelve un contexto sin padre, así un evento sin traza se publica y se atiende igual.
 */
public final class TrazasW3C {

    /** CABECERA es el header estándar en el que viaja el contexto de traza */
    public static final String CABECERA = "traceparent";

    /** PROPAGADOR es el formato W3C, fijo para que no dependa de la configuración global del SDK */
    private static final TextMapPropagator PROPAGADOR = W3CTraceContextPropagator.getInstance();

    /** EN_HEADERS reemplaza el header en lugar de repetirlo */
    private static final TextMapSetter<Headers> EN_HEADERS = (headers, clave, valor) -> {
        headers.remove(clave);
        headers.add(clave, valor.getBytes(StandardCharsets.UTF_8));
    };

    /** DE_HEADERS lee el último valor de cada header */
    private static final TextMapGetter<Headers> DE_HEADERS = new TextMapGetter<>() {
        /** keys lista los nombres de los headers del mensaje */
        @Override
        public Iterable<String> keys(Headers headers) {
            List<String> claves = new ArrayList<>();
            for (Header header : headers) {
                claves.add(header.key());
            }
            return claves;
        }

        /** get devuelve el último valor del header como texto, o null si falta */
        @Override
        public String get(Headers headers, String clave) {
            if (headers == null) {
                return null;
            }
            Header header = headers.lastHeader(clave);
            return header == null || header.value() == null
                    ? null : new String(header.value(), StandardCharsets.UTF_8);
        }
    };

    /** DE_TEXTO lee el traceparent guardado en la base como único valor */
    private static final TextMapGetter<String> DE_TEXTO = new TextMapGetter<>() {
        /** keys ofrece solo la cabecera traceparent */
        @Override
        public Iterable<String> keys(String traceparent) {
            return List.of(CABECERA);
        }

        /** get devuelve el valor guardado cuando se pide traceparent */
        @Override
        public String get(String traceparent, String clave) {
            return CABECERA.equals(clave) ? traceparent : null;
        }
    };

    private TrazasW3C() {
    }

    /** traceparentActual devuelve el traceparent del span en curso, o null si no hay uno válido */
    public static String traceparentActual() {
        Map<String, String> valores = new HashMap<>();
        PROPAGADOR.inject(Context.current(), valores, Map::put);
        return valores.get(CABECERA);
    }

    /** contextoDe arma el contexto remoto a partir de un traceparent guardado; vacío o inválido da un contexto sin padre */
    public static Context contextoDe(String traceparent) {
        if (traceparent == null || traceparent.isBlank()) {
            return Context.root();
        }
        return PROPAGADOR.extract(Context.root(), traceparent, DE_TEXTO);
    }

    /** escribir pone en los headers el contexto del span en curso, si hay uno válido */
    public static void escribir(Headers headers) {
        PROPAGADOR.inject(Context.current(), headers, EN_HEADERS);
    }

    /** leer devuelve el contexto remoto que trae el mensaje, o un contexto sin padre si no trae uno válido */
    public static Context leer(Headers headers) {
        return PROPAGADOR.extract(Context.root(), headers, DE_HEADERS);
    }
}
