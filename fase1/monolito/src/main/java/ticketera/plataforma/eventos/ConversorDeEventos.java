package ticketera.plataforma.eventos;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** ConversorDeEventos convierte el contenido JSON de una fila de la Outbox en un registro Avro */
public final class ConversorDeEventos {

    /** LOG avisa de los campos del contenido que el esquema no conoce */
    private static final Logger LOG = LoggerFactory.getLogger(ConversorDeEventos.class);

    /** JSON lee el contenido de las filas */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final EsquemasDeEventos esquemas;

    /** ConversorDeEventos recibe los esquemas de los eventos */
    public ConversorDeEventos(EsquemasDeEventos esquemas) {
        this.esquemas = esquemas;
    }

    /** convertir arma el registro del tipo indicado y falla si el tipo, el tópico o algún campo no cuadran */
    public GenericRecord convertir(String tipoEvento, String topico, String contenido) {
        Schema esquema = esquemas.porTipo(tipoEvento)
                .orElseThrow(() -> new ErrorDeConversion("Tipo de evento desconocido: " + tipoEvento));
        if (esquemas.porTopico(topico).filter(esquema::equals).isEmpty()) {
            throw new ErrorDeConversion("El tópico " + topico + " no corresponde al evento " + tipoEvento);
        }
        JsonNode objeto = leer(contenido);
        GenericData.Record registro = new GenericData.Record(esquema);
        for (Schema.Field campo : esquema.getFields()) {
            registro.put(campo.name(), valor(campo, objeto.get(campo.name())));
        }
        objeto.propertyNames().stream()
                .filter(nombre -> esquema.getField(nombre) == null)
                .forEach(nombre -> LOG.warn("Se ignora el campo {} que {} no declara", nombre, tipoEvento));
        return registro;
    }

    /** leer interpreta el contenido y exige que sea un objeto JSON */
    private static JsonNode leer(String contenido) {
        JsonNode objeto;
        try {
            objeto = JSON.readTree(contenido);
        } catch (JacksonException falla) {
            throw new ErrorDeConversion("El contenido no es JSON válido");
        }
        if (objeto == null || !objeto.isObject()) {
            throw new ErrorDeConversion("El contenido no es un objeto JSON");
        }
        return objeto;
    }

    /** valor traduce un campo JSON al tipo que pide el esquema, sin adivinar ni convertir entre tipos */
    private static Object valor(Schema.Field campo, JsonNode nodo) {
        if (nodo == null || nodo.isNull()) {
            throw new ErrorDeConversion("Falta el campo " + campo.name());
        }
        Schema tipo = campo.schema();
        return switch (tipo.getType()) {
            case STRING -> {
                if (!nodo.isString()) {
                    throw incorrecto(campo, "texto");
                }
                yield nodo.stringValue();
            }
            case LONG -> {
                if (!nodo.isIntegralNumber() || !nodo.canConvertToLong()) {
                    throw incorrecto(campo, "entero de 64 bits");
                }
                yield nodo.longValue();
            }
            case ENUM -> {
                if (!nodo.isString() || !tipo.getEnumSymbols().contains(nodo.stringValue())) {
                    throw incorrecto(campo, "uno de " + tipo.getEnumSymbols());
                }
                yield new GenericData.EnumSymbol(tipo, nodo.stringValue());
            }
            default -> throw new ErrorDeConversion("El campo " + campo.name() + " usa un tipo no soportado");
        };
    }

    /** incorrecto describe un campo cuyo tipo no es el esperado, sin repetir su valor */
    private static ErrorDeConversion incorrecto(Schema.Field campo, String esperado) {
        return new ErrorDeConversion("El campo " + campo.name() + " debe ser " + esperado);
    }
}
