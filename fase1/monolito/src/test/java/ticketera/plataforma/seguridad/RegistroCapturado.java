package ticketera.plataforma.seguridad;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/** RegistroCapturado guarda en memoria lo que escriben las clases de seguridad mientras está abierto */
final class RegistroCapturado implements AutoCloseable {

    private final Logger logger = (Logger) LoggerFactory.getLogger("ticketera.plataforma.seguridad");
    private final ListAppender<ILoggingEvent> destino = new ListAppender<>();
    private final Level nivelAnterior = logger.getLevel();

    /** RegistroCapturado empieza a capturar desde el nivel TRACE */
    RegistroCapturado() {
        destino.start();
        logger.setLevel(Level.TRACE);
        logger.addAppender(destino);
    }

    /** eventos devuelve los registros capturados con el nivel indicado */
    List<ILoggingEvent> eventos(Level nivel) {
        return destino.list.stream().filter(evento -> evento.getLevel() == nivel).toList();
    }

    /** contiene indica si algún registro incluye el texto o alguna de las partes de un token */
    boolean contiene(String token) {
        return destino.list.stream().anyMatch(evento -> {
            String mensaje = evento.getFormattedMessage();
            for (String parte : token.split("\\.")) {
                if (!parte.isEmpty() && mensaje.contains(parte)) {
                    return true;
                }
            }
            return false;
        });
    }

    /** close deja de capturar y restaura el nivel anterior */
    @Override
    public void close() {
        logger.detachAppender(destino);
        logger.setLevel(nivelAnterior);
    }
}
