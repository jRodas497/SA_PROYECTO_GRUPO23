package ticketera.ordenes.adaptador.persistencia;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

/**
 * Órdenes en PostgreSQL. La orden se inserta con ON CONFLICT sobre reserva_id: si dos CrearOrden de la misma
 * reserva compiten, PostgreSQL deja entrar a uno y el otro lee la orden ganadora.
 *
 * <p>Cada paso de la Saga es un UPDATE ... WHERE estado = desde, y en la misma sentencia (un WITH) se inserta el
 * renglón de ordenes.saga_pasos. Si otro proceso ya movió la orden, no se actualiza nada ni queda paso. El paso que
 * deja la orden RECHAZADA enciende en esa misma sentencia la bandera liberacion_pendiente, que apaga terminarLiberacion.
 */
public class OrdenesJdbc implements RepositorioOrdenes {

    private static final String COLUMNAS = "orden_id, reserva_id, comprador_id, clave_idempotencia, evento_id,"
            + " asiento_id, moneda, total_centavos, estado, reserva_expira_en, creada_en, boleto_id";

    private final JdbcClient jdbc;
    private final Supplier<String> correlacionActual;
    private final Supplier<String> trazaActual;

    public OrdenesJdbc(JdbcClient jdbc) {
        this(jdbc, () -> null);
    }

    /** OrdenesJdbc guarda en cada paso de la Saga el id de correlación de la petición o del evento en curso */
    public OrdenesJdbc(JdbcClient jdbc, Supplier<String> correlacionActual) {
        this(jdbc, correlacionActual, () -> null);
    }

    /** OrdenesJdbc guarda además el traceparent de la petición que crea la orden, para que las tareas lo reabran */
    public OrdenesJdbc(JdbcClient jdbc, Supplier<String> correlacionActual, Supplier<String> trazaActual) {
        this.jdbc = jdbc;
        this.correlacionActual = correlacionActual;
        this.trazaActual = trazaActual;
    }

    @Override
    public boolean insertarSiNoExiste(Orden o) {
        boolean insertada = jdbc.sql("INSERT INTO ordenes.ordenes (" + COLUMNAS + ", actualizada_en, correlation_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (reserva_id) DO NOTHING")
                .params(o.ordenId(), o.reservaId(), o.compradorId(), o.claveIdempotencia(), o.eventoId(),
                        o.asientoId(), o.total().moneda(), o.total().centavos(), o.estado().name(),
                        utc(o.reservaExpiraEn()), utc(o.creadaEn()), o.boletoId(), utc(o.creadaEn()),
                        correlacionActual.get())
                .update() == 1;
        if (insertada) {
            guardarTraza(o.ordenId());
        }
        return insertada;
    }

    /** guardarTraza deja el traceparent en curso junto a la orden nueva; sin traza activa no guarda nada */
    private void guardarTraza(UUID ordenId) {
        String traceparent = trazaActual.get();
        if (traceparent == null || traceparent.isBlank()) {
            return;
        }
        jdbc.sql("INSERT INTO ordenes.trazas_de_orden (orden_id, traceparent) VALUES (?, ?)")
                .params(ordenId, traceparent).update();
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

    @Override
    public boolean transicionar(UUID ordenId, EstadoOrden desde, EstadoOrden hacia, String motivo, Instant ahora) {
        return jdbc.sql("WITH movida AS (UPDATE ordenes.ordenes SET estado = :hacia, actualizada_en = :ahora,"
                        + " liberacion_pendiente = (CAST(:hacia AS text) = 'RECHAZADA')"
                        + " WHERE orden_id = :orden AND estado = :desde RETURNING orden_id)"
                        + " INSERT INTO ordenes.saga_pasos (orden_id, desde, hacia, motivo, ocurrido_en, correlation_id)"
                        + " SELECT orden_id, :desde, :hacia, :motivo, :ahora, :correlacion FROM movida")
                .param("orden", ordenId).param("desde", desde.name()).param("hacia", hacia.name())
                .param("motivo", motivo).param("ahora", utc(ahora)).param("correlacion", correlacionActual.get())
                .update() == 1;
    }

    @Override
    public boolean completar(UUID ordenId, String boletoId, Instant ahora) {
        return jdbc.sql("WITH movida AS (UPDATE ordenes.ordenes SET estado = 'COMPLETADA', boleto_id = :boleto,"
                        + " actualizada_en = :ahora WHERE orden_id = :orden AND estado = 'PENDIENTE_BOLETO'"
                        + " RETURNING orden_id)"
                        + " INSERT INTO ordenes.saga_pasos (orden_id, desde, hacia, motivo, ocurrido_en, correlation_id)"
                        + " SELECT orden_id, 'PENDIENTE_BOLETO', 'COMPLETADA', 'BOLETO_EMITIDO', :ahora, :correlacion"
                        + " FROM movida")
                .param("orden", ordenId).param("boleto", boletoId).param("ahora", utc(ahora))
                .param("correlacion", correlacionActual.get())
                .update() == 1;
    }

    @Override
    public void marcarCobroSolicitado(UUID ordenId, Instant ahora) {
        jdbc.sql("UPDATE ordenes.ordenes SET cobro_solicitado_en = ? WHERE orden_id = ? AND cobro_solicitado_en IS NULL")
                .params(utc(ahora), ordenId).update();
    }

    @Override
    public List<Orden> sinCobroSolicitado(Instant ahora, int limite) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM ordenes.ordenes"
                        + " WHERE estado = 'PENDIENTE_PAGO' AND cobro_solicitado_en IS NULL"
                        + " AND reserva_expira_en > :ahora"
                        + " ORDER BY creada_en LIMIT :limite")
                .param("ahora", utc(ahora)).param("limite", limite).query(OrdenesJdbc::leer).list();
    }

    @Override
    public List<Orden> detenidas(Instant sinCambiosDesde, int limite, Set<EstadoOrden> estados) {
        if (estados.isEmpty()) {
            return List.of();
        }
        List<String> nombres = estados.stream().map(Enum::name).toList();
        return jdbc.sql("SELECT " + COLUMNAS + " FROM ordenes.ordenes"
                        + " WHERE estado IN (:estados) AND actualizada_en < :desde ORDER BY actualizada_en LIMIT :limite")
                .param("estados", nombres).param("desde", utc(sinCambiosDesde)).param("limite", limite)
                .query(OrdenesJdbc::leer).list();
    }

    @Override
    public List<Orden> conLiberacionPendiente(Instant sinCambiosDesde, int limite) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM ordenes.ordenes"
                        + " WHERE liberacion_pendiente AND actualizada_en < :desde ORDER BY actualizada_en LIMIT :limite")
                .param("desde", utc(sinCambiosDesde)).param("limite", limite)
                .query(OrdenesJdbc::leer).list();
    }

    @Override
    public boolean terminarLiberacion(UUID ordenId, Instant ahora) {
        return jdbc.sql("UPDATE ordenes.ordenes SET liberacion_pendiente = false, actualizada_en = :ahora"
                        + " WHERE orden_id = :orden AND liberacion_pendiente")
                .param("orden", ordenId).param("ahora", utc(ahora)).update() == 1;
    }

    @Override
    public Optional<String> correlacion(UUID ordenId) {
        return jdbc.sql("SELECT correlation_id FROM ordenes.ordenes WHERE orden_id = ? AND correlation_id IS NOT NULL")
                .param(ordenId).query(String.class).optional();
    }

    @Override
    public Optional<String> traza(UUID ordenId) {
        return jdbc.sql("SELECT traceparent FROM ordenes.trazas_de_orden WHERE orden_id = ?")
                .param(ordenId).query(String.class).optional();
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
