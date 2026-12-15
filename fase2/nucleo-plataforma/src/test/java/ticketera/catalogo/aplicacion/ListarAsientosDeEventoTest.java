package ticketera.catalogo.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import ticketera.catalogo.dominio.Asiento;

/** ListarAsientosDeEventoTest comprueba la consulta de asientos por evento */
class ListarAsientosDeEventoTest {

    /** CATALOGO tiene dos asientos en un evento y uno en otro */
    private static final CatalogoEnMemoria CATALOGO = new CatalogoEnMemoria()
            .agregarAsiento("evento-1", "asiento-1", 1)
            .agregarAsiento("evento-1", "asiento-2", 2)
            .agregarAsiento("evento-2", "asiento-3", 3);

    /** devuelveSoloLosAsientosDelEvento verifica que no se mezclan los de otros eventos */
    @Test
    void devuelveSoloLosAsientosDelEvento() {
        List<String> ids = new ListarAsientosDeEvento(CATALOGO).ejecutar("evento-1").stream()
                .map(Asiento::id)
                .toList();

        assertEquals(List.of("asiento-1", "asiento-2"), ids);
    }

    /** unEventoDesconocidoNoTieneAsientos verifica que la respuesta es una lista vacía */
    @Test
    void unEventoDesconocidoNoTieneAsientos() {
        assertTrue(new ListarAsientosDeEvento(CATALOGO).ejecutar("evento-9").isEmpty());
    }

    /** rechazaUnIdVacio verifica que la consulta exige el id del evento */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void rechazaUnIdVacio(String vacio) {
        ListarAsientosDeEvento caso = new ListarAsientosDeEvento(CATALOGO);

        assertThrows(IllegalArgumentException.class, () -> caso.ejecutar(vacio));
    }
}
