package ticketera.ordenes.adaptador.catalogo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import ticketera.catalogo.aplicacion.EventoConPrecios;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.catalogo.aplicacion.RepositorioCatalogo;
import ticketera.catalogo.dominio.Asiento;
import ticketera.catalogo.dominio.Dinero;
import ticketera.catalogo.dominio.Evento;
import ticketera.catalogo.dominio.Lugar;
import ticketera.catalogo.dominio.PrecioDeZona;
import ticketera.catalogo.dominio.Zona;

/** PreciosEnCatalogoTest comprueba que Órdenes toma el precio de la zona tal como lo publica Catálogo */
class PreciosEnCatalogoTest {

    private static final Lugar ESTADIO = new Lugar("lugar-1", "Estadio");
    private static final Evento CONCIERTO = new Evento("evento-1", "Concierto", ESTADIO,
            Instant.parse("2026-12-20T02:00:00Z"));
    private static final Evento PARTIDO = new Evento("evento-2", "Partido", ESTADIO,
            Instant.parse("2026-12-27T02:00:00Z"));

    private final PreciosEnCatalogo precios = new PreciosEnCatalogo(new ListarEventos(new RepositorioCatalogo() {
        @Override
        public List<EventoConPrecios> listarEventos() {
            return List.of(
                    new EventoConPrecios(CONCIERTO, List.of(
                            precio("evento-1", "vip", 75_000),
                            precio("evento-1", "general", 25_000))),
                    new EventoConPrecios(PARTIDO, List.of(precio("evento-2", "vip", 50_000))));
        }

        @Override
        public List<Asiento> listarAsientosDeEvento(String eventoId) {
            return List.of();
        }
    }));

    private static PrecioDeZona precio(String eventoId, String zonaId, long centavos) {
        return new PrecioDeZona(eventoId, new Zona(zonaId, "lugar-1", zonaId), new Dinero("GTQ", centavos));
    }

    @Test
    void devuelveElPrecioDeLaZonaEnEseEvento() {
        assertEquals(Optional.of(new ticketera.ordenes.dominio.Dinero("GTQ", 25_000)),
                precios.precio("evento-1", "general"));
        assertEquals(Optional.of(new ticketera.ordenes.dominio.Dinero("GTQ", 50_000)),
                precios.precio("evento-2", "vip"));
    }

    @Test
    void sinEventoOSinZonaNoHayPrecio() {
        assertEquals(Optional.empty(), precios.precio("evento-3", "vip"));
        assertEquals(Optional.empty(), precios.precio("evento-2", "general"));
    }
}
