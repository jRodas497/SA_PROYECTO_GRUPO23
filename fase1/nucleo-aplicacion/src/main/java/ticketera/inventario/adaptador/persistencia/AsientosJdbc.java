package ticketera.inventario.adaptador.persistencia;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.inventario.dominio.EstadoAsiento;

/**
 * Asientos por evento en PostgreSQL. Cada cambio de estado es un solo UPDATE condicional: PostgreSQL bloquea la
 * fila, y quien llega después vuelve a evaluar el WHERE con el valor ya cambiado y actualiza 0 filas.
 */
public class AsientosJdbc implements RepositorioAsientos {

    private static final String COLUMNAS = "evento_id, asiento_id, zona_id, seccion, fila, numero, estado, reserva_id";

    private final JdbcClient jdbc;

    public AsientosJdbc(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<AsientoEvento> buscar(String eventoId, String asientoId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM inventario.asientos_evento WHERE evento_id = ? AND asiento_id = ?")
                .params(eventoId, asientoId).query(AsientosJdbc::leer).optional();
    }

    @Override
    public List<AsientoEvento> listar(String eventoId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM inventario.asientos_evento WHERE evento_id = ?"
                + " ORDER BY zona_id, seccion, fila, numero").param(eventoId).query(AsientosJdbc::leer).list();
    }

    @Override
    public Map<String, Long> disponiblesPorZona(String eventoId) {
        Map<String, Long> conteo = new LinkedHashMap<>();
        jdbc.sql("SELECT zona_id, count(*) FILTER (WHERE estado = 'DISPONIBLE') FROM inventario.asientos_evento"
                + " WHERE evento_id = ? GROUP BY zona_id ORDER BY zona_id").param(eventoId)
                .query(rs -> {
                    conteo.put(rs.getString(1), rs.getLong(2));
                });
        return conteo;
    }

    @Override
    public int insertarSiNoExisten(List<AsientoEvento> asientos) {
        int insertados = 0;
        for (AsientoEvento a : asientos) {
            insertados += jdbc.sql("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)"
                    + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (evento_id, asiento_id) DO NOTHING")
                    .params(a.eventoId(), a.asientoId(), a.zonaId(), a.seccion(), a.fila(), a.numero()).update();
        }
        return insertados;
    }

    @Override
    public boolean reservarSiDisponible(String eventoId, String asientoId, UUID reservaId) {
        return jdbc.sql("UPDATE inventario.asientos_evento SET estado = 'RESERVADO', reserva_id = ?, version = version + 1"
                + " WHERE evento_id = ? AND asiento_id = ? AND estado = 'DISPONIBLE'")
                .params(reservaId, eventoId, asientoId).update() == 1;
    }

    @Override
    public boolean venderSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
        return jdbc.sql("UPDATE inventario.asientos_evento SET estado = 'VENDIDO', version = version + 1"
                + " WHERE evento_id = ? AND asiento_id = ? AND estado = 'RESERVADO' AND reserva_id = ?")
                .params(eventoId, asientoId, reservaId).update() == 1;
    }

    @Override
    public boolean liberarSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
        return jdbc.sql("UPDATE inventario.asientos_evento SET estado = 'DISPONIBLE', reserva_id = NULL, version = version + 1"
                + " WHERE evento_id = ? AND asiento_id = ? AND estado = 'RESERVADO' AND reserva_id = ?")
                .params(eventoId, asientoId, reservaId).update() == 1;
    }

    private static AsientoEvento leer(ResultSet rs, int fila) throws SQLException {
        return new AsientoEvento(rs.getString("evento_id"), rs.getString("asiento_id"), rs.getString("zona_id"),
                rs.getString("seccion"), rs.getString("fila"), rs.getInt("numero"),
                EstadoAsiento.valueOf(rs.getString("estado")), rs.getObject("reserva_id", UUID.class));
    }
}
