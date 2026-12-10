package ticketera.catalogo.adaptador.persistencia;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.catalogo.aplicacion.EventoConPrecios;
import ticketera.catalogo.aplicacion.RepositorioCatalogo;
import ticketera.catalogo.dominio.Asiento;
import ticketera.catalogo.dominio.Dinero;
import ticketera.catalogo.dominio.Evento;
import ticketera.catalogo.dominio.Lugar;
import ticketera.catalogo.dominio.PrecioDeZona;
import ticketera.catalogo.dominio.Zona;

/** RepositorioCatalogoJdbc lee los datos de Catálogo de su esquema en PostgreSQL */
public class RepositorioCatalogoJdbc implements RepositorioCatalogo {

    /** CONSULTA_EVENTOS devuelve una fila por evento y zona, sin descartar los eventos que no tienen precios */
    private static final String CONSULTA_EVENTOS = """
            SELECT e.id AS evento_id, e.nombre AS evento_nombre, e.fecha,
                   l.id AS lugar_id, l.nombre AS lugar_nombre,
                   z.id AS zona_id, z.nombre AS zona_nombre, p.moneda, p.centavos
              FROM catalogo.evento e
              JOIN catalogo.lugar l ON l.id = e.lugar_id
              LEFT JOIN catalogo.precio_evento_zona p ON p.evento_id = e.id
              LEFT JOIN catalogo.zona z ON z.id = p.zona_id
             ORDER BY e.fecha, e.id, p.centavos DESC, z.nombre
            """;

    /** CONSULTA_ASIENTOS devuelve los asientos del lugar del evento en las zonas que tienen precio para él */
    private static final String CONSULTA_ASIENTOS = """
            SELECT a.id, a.lugar_id, a.zona_id, a.seccion, a.fila, a.numero
              FROM catalogo.evento e
              JOIN catalogo.precio_evento_zona p ON p.evento_id = e.id
              JOIN catalogo.asiento a ON a.zona_id = p.zona_id AND a.lugar_id = e.lugar_id
             WHERE e.id = :eventoId
             ORDER BY a.seccion, length(a.fila), a.fila, a.numero
            """;

    private final JdbcClient jdbc;

    /** RepositorioCatalogoJdbc recibe el cliente conectado a la base de datos */
    public RepositorioCatalogoJdbc(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** listarEventos lee en una sola consulta los eventos con sus precios y los agrupa por evento en orden de fecha */
    @Override
    public List<EventoConPrecios> listarEventos() {
        Map<Evento, List<PrecioDeZona>> cartelera = new LinkedHashMap<>();
        jdbc.sql(CONSULTA_EVENTOS).query((RowCallbackHandler) fila -> agregar(fila, cartelera));
        return cartelera.entrySet().stream()
                .map(entrada -> new EventoConPrecios(entrada.getKey(), entrada.getValue()))
                .toList();
    }

    /** listarAsientosDeEvento devuelve una lista vacía si el id no es un UUID o no corresponde a ningún evento */
    @Override
    public List<Asiento> listarAsientosDeEvento(String eventoId) {
        UUID id;
        try {
            id = UUID.fromString(eventoId);
        } catch (IllegalArgumentException noEsUuid) {
            return List.of();
        }
        return jdbc.sql(CONSULTA_ASIENTOS)
                .param("eventoId", id)
                .query(RepositorioCatalogoJdbc::asiento)
                .list();
    }

    /** agregar convierte una fila en su evento y, si trae zona, le suma el precio */
    private static void agregar(ResultSet fila, Map<Evento, List<PrecioDeZona>> cartelera) throws SQLException {
        Evento evento = new Evento(
                fila.getString("evento_id"),
                fila.getString("evento_nombre"),
                new Lugar(fila.getString("lugar_id"), fila.getString("lugar_nombre")),
                fila.getObject("fecha", OffsetDateTime.class).toInstant());
        List<PrecioDeZona> precios = cartelera.computeIfAbsent(evento, nuevo -> new ArrayList<>());
        String zonaId = fila.getString("zona_id");
        if (zonaId != null) {
            precios.add(new PrecioDeZona(
                    evento.id(),
                    new Zona(zonaId, evento.lugar().id(), fila.getString("zona_nombre")),
                    new Dinero(fila.getString("moneda"), fila.getLong("centavos"))));
        }
    }

    /** asiento convierte una fila en un asiento */
    private static Asiento asiento(ResultSet fila, int indice) throws SQLException {
        return new Asiento(
                fila.getString("id"),
                fila.getString("lugar_id"),
                fila.getString("zona_id"),
                fila.getString("seccion"),
                fila.getString("fila"),
                fila.getInt("numero"));
    }
}
