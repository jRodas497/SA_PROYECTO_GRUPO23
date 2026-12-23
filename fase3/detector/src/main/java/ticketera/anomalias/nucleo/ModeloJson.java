package ticketera.anomalias.nucleo;

import tools.jackson.databind.json.JsonMapper;

/** Lee y escribe el artefacto del modelo. */
public final class ModeloJson {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ModeloJson() {
    }

    public static Modelo leer(byte[] contenido) {
        return JSON.readValue(contenido, Modelo.class);
    }

    public static byte[] escribir(Modelo modelo) {
        return JSON.writeValueAsBytes(modelo);
    }
}
