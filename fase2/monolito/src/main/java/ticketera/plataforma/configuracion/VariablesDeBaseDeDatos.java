package ticketera.plataforma.configuracion;

import java.util.List;
import org.springframework.core.env.Environment;

/** VariablesDeBaseDeDatos exige que existan las variables de conexión que no tienen valor por defecto */
public final class VariablesDeBaseDeDatos {

    /** OBLIGATORIAS son las variables sin valor por defecto que usa la fuente de datos */
    public static final List<String> OBLIGATORIAS = List.of("POSTGRES_BASE", "POSTGRES_USUARIO", "POSTGRES_CONTRASENA");

    /** VariablesDeBaseDeDatos impide crear instancias porque solo ofrece una validación estática */
    private VariablesDeBaseDeDatos() {
    }

    /** exigir lanza una excepción con todas las variables ausentes o vacías del entorno recibido */
    public static void exigir(Environment entorno) {
        List<String> faltantes = OBLIGATORIAS.stream()
                .filter(nombre -> {
                    String valor = entorno.getProperty(nombre);
                    return valor == null || valor.isBlank();
                })
                .toList();
        if (!faltantes.isEmpty()) {
            throw new VariablesFaltantesException(faltantes);
        }
    }
}
