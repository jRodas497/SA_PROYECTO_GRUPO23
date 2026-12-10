package ticketera.catalogo.dominio;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** ValidacionesDeDominioTest comprueba los datos que las entidades de Catálogo rechazan */
class ValidacionesDeDominioTest {

    /** FECHA es un instante cualquiera para construir eventos */
    private static final Instant FECHA = Instant.parse("2027-01-01T00:00:00Z");

    /** LUGAR es un lugar válido */
    private static final Lugar LUGAR = new Lugar("lugar-1", "Lugar");

    /** ZONA es una zona válida de LUGAR */
    private static final Zona ZONA = new Zona("zona-1", "lugar-1", "Zona");

    /** PRECIO es un monto válido */
    private static final Dinero PRECIO = new Dinero("GTQ", 100);

    /** elDineroAceptaCero verifica que un monto de cero es válido */
    @Test
    void elDineroAceptaCero() {
        assertEquals(0, new Dinero("GTQ", 0).centavos());
    }

    /** elDineroRechazaMontosNegativos verifica que no existe un precio menor que cero */
    @Test
    void elDineroRechazaMontosNegativos() {
        assertRechaza(() -> new Dinero("GTQ", -1));
    }

    /** losTextosObligatoriosNoAdmitenVacio verifica cada id, nombre, moneda, sección y fila */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void losTextosObligatoriosNoAdmitenVacio(String vacio) {
        assertRechaza(() -> new Dinero(vacio, 1));
        assertRechaza(() -> new Lugar(vacio, "Lugar"));
        assertRechaza(() -> new Lugar("lugar-1", vacio));
        assertRechaza(() -> new Zona(vacio, "lugar-1", "Zona"));
        assertRechaza(() -> new Zona("zona-1", vacio, "Zona"));
        assertRechaza(() -> new Zona("zona-1", "lugar-1", vacio));
        assertRechaza(() -> new Evento(vacio, "Evento", LUGAR, FECHA));
        assertRechaza(() -> new Evento("evento-1", vacio, LUGAR, FECHA));
        assertRechaza(() -> new PrecioDeZona(vacio, ZONA, PRECIO));
        assertRechaza(() -> new Asiento(vacio, "lugar-1", "zona-1", "A", "1", 1));
        assertRechaza(() -> new Asiento("asiento-1", vacio, "zona-1", "A", "1", 1));
        assertRechaza(() -> new Asiento("asiento-1", "lugar-1", vacio, "A", "1", 1));
        assertRechaza(() -> new Asiento("asiento-1", "lugar-1", "zona-1", vacio, "1", 1));
        assertRechaza(() -> new Asiento("asiento-1", "lugar-1", "zona-1", "A", vacio, 1));
    }

    /** elEventoExigeLugarYFecha verifica los dos datos que no son texto */
    @Test
    void elEventoExigeLugarYFecha() {
        assertRechaza(() -> new Evento("evento-1", "Evento", null, FECHA));
        assertRechaza(() -> new Evento("evento-1", "Evento", LUGAR, null));
    }

    /** elPrecioDeZonaExigeZonaYPrecio verifica que no hay precios incompletos */
    @Test
    void elPrecioDeZonaExigeZonaYPrecio() {
        assertRechaza(() -> new PrecioDeZona("evento-1", null, PRECIO));
        assertRechaza(() -> new PrecioDeZona("evento-1", ZONA, null));
    }

    /** elAsientoExigeUnNumeroPositivo verifica el límite inferior del número */
    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void elAsientoExigeUnNumeroPositivo(int numero) {
        assertRechaza(() -> new Asiento("asiento-1", "lugar-1", "zona-1", "A", "1", numero));
    }

    /** losDatosCompletosSeAceptan verifica que las entidades válidas se construyen */
    @Test
    void losDatosCompletosSeAceptan() {
        assertDoesNotThrow(() -> new Evento("evento-1", "Evento", LUGAR, FECHA));
        assertDoesNotThrow(() -> new PrecioDeZona("evento-1", ZONA, PRECIO));
        assertDoesNotThrow(() -> new Asiento("asiento-1", "lugar-1", "zona-1", "A", "1", 1));
    }

    /** assertRechaza verifica que la construcción falla por un argumento inválido */
    private static void assertRechaza(Runnable construccion) {
        assertThrows(IllegalArgumentException.class, construccion::run);
    }
}
