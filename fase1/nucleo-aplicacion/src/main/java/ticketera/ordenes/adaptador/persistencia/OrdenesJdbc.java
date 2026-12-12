package ticketera.ordenes.adaptador.persistencia;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

/**
 * Órdenes en PostgreSQL. La orden se inserta con ON CONFLICT sobre reserva_id: si dos CrearOrden de la misma
 * reserva compiten, PostgreSQL deja entrar a uno y el otro lee la orden ganadora.
 */
public class OrdenesJdbc implements RepositorioOrdenes {

    private static final String COLUMNAS = "orden_id, reserva_id, comprador_id, clave_idempotencia, evento_id,"
            + " asiento_id, moneda, total_centavos, estado, reserva_expira_en, creada_en, boleto_id";

    private final JdbcClient jdbc;

    public OrdenesJdbc(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean insertarSiNoExiste(Orden o) {
        return jdbc.sql("INSERT INTO ordenes.ordenes (" + COLUMNAS + ", actualizada_en)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (reserva_id) DO NOTHING")
                .params(o.ordenId(), o.reservaId(), o.compradorId(), o.claveIdempotencia(), o.eventoId(),
                        o.asientoId(), o.total().moneda(), o.total().centavos(), o.estado().name(),
                        utc(o.reservaExpiraEn()), utc(o.creadaEn()), o.boletoId(), utc(o.creadaEn()))
                .update() == 1;
    }

    @Override
    public Optional<Orden> buscar(UUID ordenId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM ordenes.ordenes WHERE orden_id = ?")
                .param(ordenId).query(OrdenesJdbc::leer).optional();
    }

    @Override
    public Optional<Orden> buscarPorReserva(UUID reservaId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM ordenes.ordenes WHERE reserva_id = ?")
                .param(reservaId).query(OrdenesJdbc::leer).optional();
    }

    static OffsetDateTime utc(Instant instante) {
        return instante == null ? null : instante.atOffset(ZoneOffset.UTC);
    }

    private static Orden leer(ResultSet rs, int fila) throws SQLException {
        return new Orden(rs.getObject("orden_id", UUID.class), rs.getObject("reserva_id", UUID.class),
                rs.getString("comprador_id"), rs.getString("clave_idempotencia"), rs.getString("evento_id"),
                rs.getString("asiento_id"), new Dinero(rs.getString("moneda"), rs.getLong("total_centavos")),
                EstadoOrden.valueOf(rs.getString("estado")),
                rs.getObject("reserva_expira_en", OffsetDateTime.class).toInstant(),
                rs.getObject("creada_en", OffsetDateTime.class).toInstant(),
                rs.getString("boleto_id"));
    }
}
