package ticketera.plataforma.seguridad;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.stream.Stream;
import org.slf4j.LoggerFactory;

/** RegistroCapturado guarda en memoria lo que escriben las clases de un paquete mientras está abierto */
public final class RegistroCapturado implements AutoCloseable {

    private final Logger logger;
    private final ListAppender<ILoggingEvent> destino = new ListAppender<>() {
        /** append fija el MDC en el momento del registro, como hace un appender real */
        @Override
        protected void append(ILoggingEvent evento) {
            evento.getMDCPropertyMap();
            super.append(evento);
        }
    };
    private final Level nivelAnterior;

    /** RegistroCapturado captura las clases de seguridad desde el nivel TRACE */
    RegistroCapturado() {
        this("ticketera.plataforma.seguridad");
    }

    /** RegistroCapturado captura el logger indicado desde el nivel TRACE */
    public RegistroCapturado(String nombre) {
        logger = (Logger) LoggerFactory.getLogger(nombre);
        nivelAnterior = logger.getLevel();
        destino.start();
        logger.setLevel(Level.TRACE);
        logger.addAppender(destino);
    }

    /** todos devuelve los registros capturados en orden */
    public List<ILoggingEvent> todos() {
        return List.copyOf(destino.list);
    }

    /** eventos devuelve los registros capturados con el nivel indicado */
    public List<ILoggingEvent> eventos(Level nivel) {
        return destino.list.stream().filter(evento -> evento.getLevel() == nivel).toList();
    }

    /** contiene indica si algún registro incluye, en su mensaje o en sus campos, el texto o alguna parte de un token */
    public boolean contiene(String token) {
        return destino.list.stream().flatMap(RegistroCapturado::textos).anyMatch(texto -> {
            for (String parte : token.split("\\.")) {
                if (!parte.isEmpty() && texto.contains(parte)) {
                    return true;
                }
            }
            return false;
        });
    }

    /** textos reúne el mensaje, los valores clave-valor y el MDC de un registro */
    private static Stream<String> textos(ILoggingEvent evento) {
        Stream<String> pares = evento.getKeyValuePairs() == null
                ? Stream.empty()
                : evento.getKeyValuePairs().stream().map(par -> String.valueOf(par.value));
        return Stream.concat(Stream.of(evento.getFormattedMessage()),
                Stream.concat(pares, evento.getMDCPropertyMap().values().stream()));
    }

    /** close deja de capturar y restaura el nivel anterior */
    @Override
    public void close() {
        logger.detachAppender(destino);
        logger.setLevel(nivelAnterior);
    }
}
