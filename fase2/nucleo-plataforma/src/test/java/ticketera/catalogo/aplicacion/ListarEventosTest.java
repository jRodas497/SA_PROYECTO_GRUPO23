package ticketera.catalogo.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ListarEventosTest comprueba el orden y el contenido de la cartelera */
class ListarEventosTest {

    /** devuelveLosEventosPorFechaAscendente verifica el orden aunque el repositorio los entregue desordenados */
    @Test
    void devuelveLosEventosPorFechaAscendente() {
        CatalogoEnMemoria catalogo = new CatalogoEnMemoria()
                .agregarEvento("abril", "2027-04-17T21:00:00Z")
                .agregarEvento("febrero", "2027-02-14T02:00:00Z")
                .agregarEvento("marzo", "2027-03-20T23:00:00Z");

        assertEquals(List.of("febrero", "marzo", "abril"), ids(catalogo));
    }

    /** desempataPorIdLosEventosDeLaMismaFecha verifica que el orden es estable */
    @Test
    void desempataPorIdLosEventosDeLaMismaFecha() {
        CatalogoEnMemoria catalogo = new CatalogoEnMemoria()
                .agregarEvento("b", "2027-02-14T02:00:00Z")
                .agregarEvento("a", "2027-02-14T02:00:00Z");

        assertEquals(List.of("a", "b"), ids(catalogo));
    }

    /** incluyeLosEventosYaPasados verifica que no se filtra por fecha */
    @Test
    void incluyeLosEventosYaPasados() {
        CatalogoEnMemoria catalogo = new CatalogoEnMemoria().agregarEvento("pasado", "2000-01-01T00:00:00Z");

        assertEquals(List.of("pasado"), ids(catalogo));
    }

    /** conservaLasZonasConSusPrecios verifica que el caso de uso no altera los precios */
    @Test
    void conservaLasZonasConSusPrecios() {
        CatalogoEnMemoria catalogo = new CatalogoEnMemoria().agregarEvento("a", "2027-02-14T02:00:00Z");

        EventoConPrecios evento = new ListarEventos(catalogo).ejecutar().getFirst();

        assertEquals(1, evento.precios().size());
        assertEquals("zona-1", evento.precios().getFirst().zona().id());
        assertEquals(100, evento.precios().getFirst().precio().centavos());
    }

    /** unCatalogoVacioDevuelveUnaListaVacia verifica que no tener eventos no es un error */
    @Test
    void unCatalogoVacioDevuelveUnaListaVacia() {
        assertTrue(new ListarEventos(new CatalogoEnMemoria()).ejecutar().isEmpty());
    }

    /** ids ejecuta el caso de uso y devuelve los ids en el orden de la respuesta */
    private static List<String> ids(CatalogoEnMemoria catalogo) {
        return new ListarEventos(catalogo).ejecutar().stream().map(e -> e.evento().id()).toList();
    }
}
