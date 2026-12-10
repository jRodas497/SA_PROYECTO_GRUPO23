package ticketera.catalogo.aplicacion;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import ticketera.catalogo.dominio.Asiento;
import ticketera.catalogo.dominio.Dinero;
import ticketera.catalogo.dominio.Evento;
import ticketera.catalogo.dominio.Lugar;
import ticketera.catalogo.dominio.PrecioDeZona;
import ticketera.catalogo.dominio.Zona;

/** CatalogoEnMemoria es un repositorio de prueba que entrega los datos en el orden en que se agregan */
final class CatalogoEnMemoria implements RepositorioCatalogo {

    private final List<EventoConPrecios> eventos = new ArrayList<>();
    private final Map<String, List<Asiento>> asientos = new HashMap<>();

    /** agregarEvento guarda un evento de una zona con la fecha indicada */
    CatalogoEnMemoria agregarEvento(String id, String fecha) {
        Evento evento = new Evento(id, "Evento " + id, new Lugar("lugar-1", "Lugar"), Instant.parse(fecha));
        PrecioDeZona precio =
                new PrecioDeZona(id, new Zona("zona-1", "lugar-1", "Zona"), new Dinero("GTQ", 100));
        eventos.add(new EventoConPrecios(evento, List.of(precio)));
        return this;
    }

    /** agregarAsiento guarda un asiento como parte del evento indicado */
    CatalogoEnMemoria agregarAsiento(String eventoId, String asientoId, int numero) {
        asientos.computeIfAbsent(eventoId, nuevo -> new ArrayList<>())
                .add(new Asiento(asientoId, "lugar-1", "zona-1", "A", "1", numero));
        return this;
    }

    /** listarEventos devuelve los eventos sin ordenarlos */
    @Override
    public List<EventoConPrecios> listarEventos() {
        return List.copyOf(eventos);
    }

    /** listarAsientosDeEvento devuelve los asientos del evento, o una lista vacía */
    @Override
    public List<Asiento> listarAsientosDeEvento(String eventoId) {
        return List.copyOf(asientos.getOrDefault(eventoId, List.of()));
    }
}
