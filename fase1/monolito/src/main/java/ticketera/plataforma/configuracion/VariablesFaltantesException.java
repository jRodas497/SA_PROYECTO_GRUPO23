package ticketera.plataforma.configuracion;

import java.util.List;

/** VariablesFaltantesException indica que faltan variables de entorno obligatorias para conectar con PostgreSQL */
public final class VariablesFaltantesException extends IllegalStateException {

    private final List<String> faltantes;

    /** VariablesFaltantesException recibe los nombres de las variables que faltan y arma el mensaje */
    public VariablesFaltantesException(List<String> faltantes) {
        super("Faltan variables de entorno obligatorias para conectar con PostgreSQL: " + String.join(", ", faltantes));
        this.faltantes = List.copyOf(faltantes);
    }

    /** faltantes devuelve los nombres de las variables que no tienen valor */
    public List<String> faltantes() {
        return faltantes;
    }
}
