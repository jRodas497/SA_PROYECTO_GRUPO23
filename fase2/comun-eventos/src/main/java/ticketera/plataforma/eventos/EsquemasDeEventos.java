package ticketera.plataforma.eventos;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.avro.Schema;

/** EsquemasDeEventos carga del classpath los esquemas Avro y los entrega por tipo de evento o por tópico */
public final class EsquemasDeEventos {

    /** TOPICOS relaciona cada tipo de evento con el tópico donde se publica */
    private static final Map<String, String> TOPICOS = Map.of(
            "ReservaCreada", "reserva-creada",
            "ReservaExpirada", "reserva-expirada",
            "OrdenCreada", "orden-creada",
            "PagoAprobado", "pago-aprobado",
            "PagoRechazado", "pago-rechazado",
            "BoletoEmitido", "boleto-emitido");

    /** CARPETA es la ruta del classpath donde el empaquetado deja los archivos avsc */
    private static final String CARPETA = "/avro/";

    private final Map<String, Schema> porTipo = new LinkedHashMap<>();
    private final Map<String, Schema> porTopico;

    /** EsquemasDeEventos lee todos los esquemas al crearse, para que un archivo ausente o dañado detenga el arranque */
    public EsquemasDeEventos() {
        TOPICOS.keySet().forEach(tipo -> porTipo.put(tipo, leer(tipo)));
        this.porTopico = TOPICOS.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getValue, entrada -> porTipo.get(entrada.getKey())));
    }

    /** porTipo devuelve el esquema del tipo de evento, o vacío si el tipo no existe */
    public Optional<Schema> porTipo(String tipoEvento) {
        return Optional.ofNullable(porTipo.get(tipoEvento));
    }

    /** porTopico devuelve el esquema de los mensajes de un tópico, o vacío si el tópico no existe */
    public Optional<Schema> porTopico(String topico) {
        return Optional.ofNullable(porTopico.get(topico));
    }

    /** leer interpreta el archivo avsc de un tipo de evento */
    private static Schema leer(String tipo) {
        String ruta = CARPETA + tipo + ".avsc";
        try (InputStream origen = EsquemasDeEventos.class.getResourceAsStream(ruta)) {
            if (origen == null) {
                throw new IllegalStateException("Falta el esquema " + ruta + " en el classpath");
            }
            return new Schema.Parser().parse(origen);
        } catch (IOException falla) {
            throw new UncheckedIOException("No se pudo leer el esquema " + ruta, falla);
        }
    }
}
