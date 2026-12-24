package ticketera.plataforma.outbox;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;
import ticketera.plataforma.observabilidad.TrazasW3C;

/** ProductorFalso anota los envíos en memoria y falla con las filas que se le indiquen */
final class ProductorFalso implements ProductorDeEventos {

    /** Envio es lo que recibió el productor en una llamada */
    record Envio(EventoPendiente evento, GenericRecord registro, String correlacion) {
    }

    final List<Envio> envios = new ArrayList<>();
    final List<UUID> intentados = new ArrayList<>();
    final List<String> trazas = new ArrayList<>();
    final Set<UUID> queFallan = new HashSet<>();
    boolean cerrado;

    /** enviar anota el intento, el traceparent activo y el envío y devuelve su posición, salvo que la fila esté marcada para fallar */
    @Override
    public Confirmacion enviar(EventoPendiente evento, GenericRecord registro, String correlacion) {
        intentados.add(evento.id());
        trazas.add(TrazasW3C.traceparentActual());
        if (queFallan.contains(evento.id())) {
            throw new FalloDeEnvio(new IllegalStateException("broker caído"));
        }
        envios.add(new Envio(evento, registro, correlacion));
        return new Confirmacion(0, envios.size() - 1L);
    }

    /** close anota que se cerró */
    @Override
    public void close() {
        cerrado = true;
    }

    /** publicados devuelve los ids de las filas enviadas, en orden */
    List<UUID> publicados() {
        return envios.stream().map(envio -> envio.evento().id()).toList();
    }
}
