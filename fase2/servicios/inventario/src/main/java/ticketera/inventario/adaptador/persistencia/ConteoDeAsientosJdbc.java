package ticketera.inventario.adaptador.persistencia;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.inventario.aplicacion.puertos.ConteoDeAsientos;

/**
 * ConteoDeAsientosJdbc cuenta en PostgreSQL, con un solo SELECT agrupado y sin bloqueos de fila, los asientos
 * DISPONIBLE de cada evento (la misma definición de disponiblesPorZona) y los RESERVADO cuya reserva sigue ACTIVA
 * y no ha vencido; los eventos sin asientos de esos dos estados no aparecen
 */
public class ConteoDeAsientosJdbc implements ConteoDeAsientos {

    private static final String CONSULTA = "SELECT a.evento_id,"
            + " count(*) FILTER (WHERE a.estado = 'DISPONIBLE'),"
            + " count(*) FILTER (WHERE a.estado = 'RESERVADO' AND r.estado = 'ACTIVA' AND r.expires_at > ?)"
            + " FROM inventario.asientos_evento a LEFT JOIN inventario.reservas r ON r.reserva_id = a.reserva_id"
            + " WHERE a.estado IN ('DISPONIBLE', 'RESERVADO') GROUP BY a.evento_id ORDER BY a.evento_id";

    private final JdbcClient jdbc;

    /** ConteoDeAsientosJdbc recibe el cliente JDBC de la base de Inventario */
    public ConteoDeAsientosJdbc(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** porEvento ejecuta la consulta agrupada con el instante recibido como límite de vigencia de las reservas */
    @Override
    public Map<String, ConteoPorEvento> porEvento(Instant ahora) {
        Map<String, ConteoPorEvento> conteo = new LinkedHashMap<>();
        jdbc.sql(CONSULTA).param(Timestamp.from(ahora)).query(rs -> {
            conteo.put(rs.getString(1), new ConteoPorEvento(rs.getLong(2), rs.getLong(3)));
        });
        return conteo;
    }
}
