package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/** VariablesDeBaseDeDatosTest comprueba que la validación detecta las variables ausentes o vacías sin depender del entorno real */
class VariablesDeBaseDeDatosTest {

    /** entorno crea un entorno aislado que solo contiene los valores recibidos */
    private static StandardEnvironment entorno(Map<String, Object> valores) {
        StandardEnvironment entorno = new StandardEnvironment();
        entorno.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        entorno.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        entorno.getPropertySources().addFirst(new MapPropertySource("prueba", valores));
        return entorno;
    }

    /** aceptaElEntornoCompleto verifica que no se lanza nada cuando están las tres variables */
    @Test
    void aceptaElEntornoCompleto() {
        Map<String, Object> valores = new HashMap<>();
        VariablesDeBaseDeDatos.OBLIGATORIAS.forEach(nombre -> valores.put(nombre, "valor"));

        assertDoesNotThrow(() -> VariablesDeBaseDeDatos.exigir(entorno(valores)));
    }

    /** informaLaVariableAusente verifica que el mensaje nombra la variable que falta */
    @Test
    void informaLaVariableAusente() {
        Map<String, Object> valores = new HashMap<>();
        valores.put("POSTGRES_BASE", "valor");
        valores.put("POSTGRES_CONTRASENA", "valor");

        VariablesFaltantesException error = assertThrows(VariablesFaltantesException.class,
                () -> VariablesDeBaseDeDatos.exigir(entorno(valores)));

        assertEquals(List.of("POSTGRES_USUARIO"), error.faltantes());
        assertEquals("Faltan variables de entorno obligatorias para conectar con PostgreSQL: POSTGRES_USUARIO",
                error.getMessage());
    }

    /** trataComoAusenteUnValorVacio verifica que una variable vacía cuenta como ausente y que se listan todas las ausentes */
    @Test
    void trataComoAusenteUnValorVacio() {
        Map<String, Object> valores = new HashMap<>();
        valores.put("POSTGRES_BASE", "  ");

        VariablesFaltantesException error = assertThrows(VariablesFaltantesException.class,
                () -> VariablesDeBaseDeDatos.exigir(entorno(valores)));

        assertEquals(VariablesDeBaseDeDatos.OBLIGATORIAS, error.faltantes());
    }
}
