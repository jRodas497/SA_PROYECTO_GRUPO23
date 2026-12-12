package ticketera.pagos.adaptador.persistencia;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.dominio.EstadoPago;
import ticketera.pagos.dominio.MotivoRechazo;
import ticketera.pagos.dominio.Pago;

/**
 * Pagos en PostgreSQL. El pago se inserta con ON CONFLICT sobre orden_id, y aprobar y revertir son UPDATE
 * condicionados al estado: si compiten, PostgreSQL deja ganar a uno solo.
 */
public class PagosJdbc implements RepositorioPagos {

    private static final String COLUMNAS = "pago_id, orden_id, reserva_id, monto_centavos, moneda, estado, motivo,"
            + " aprobar_en, creado_en";

    private final JdbcClient jdbc;

    public PagosJdbc(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean insertarSiNoExiste(Pago p) {
        return jdbc.sql("INSERT INTO pagos.pagos (" + COLUMNAS + ", actualizado_en)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (orden_id) DO NOTHING")
                .params(p.pagoId(), p.ordenId(), p.reservaId(), p.montoCentavos(), p.moneda(), p.estado().name(),
                        p.motivo() == null ? null : p.motivo().name(), utc(p.aprobarEn()), utc(p.creadoEn()),
                        utc(p.creadoEn()))
                .update() == 1;
    }

    @Override
    public Optional<Pago> buscarPorOrden(UUID ordenId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM pagos.pagos WHERE orden_id = ?")
                .param(ordenId).query(PagosJdbc::leer).optional();
    }

    @Override
    public List<Pago> pendientesPorAprobar(Instant ahora, int limite) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM pagos.pagos WHERE estado = 'PENDIENTE' AND aprobar_en <= ?"
                + " ORDER BY aprobar_en LIMIT ?")
                .params(utc(ahora), limite).query(PagosJdbc::leer).list();
    }

    @Override
    public boolean aprobarSiPendiente(UUID pagoId, Instant ahora) {
        return jdbc.sql("UPDATE pagos.pagos SET estado = 'APROBADO', actualizado_en = ?"
                + " WHERE pago_id = ? AND estado = 'PENDIENTE'")
                .params(utc(ahora), pagoId).update() == 1;
    }

    @Override
    public boolean revertirSiAprobado(UUID ordenId, Instant ahora) {
        return jdbc.sql("UPDATE pagos.pagos SET estado = 'REVERTIDO', actualizado_en = ?"
                + " WHERE orden_id = ? AND estado = 'APROBADO'")
                .params(utc(ahora), ordenId).update() == 1;
    }

    static OffsetDateTime utc(Instant instante) {
        return instante == null ? null : instante.atOffset(ZoneOffset.UTC);
    }

    private static Pago leer(ResultSet rs, int fila) throws SQLException {
        String motivo = rs.getString("motivo");
        OffsetDateTime aprobarEn = rs.getObject("aprobar_en", OffsetDateTime.class);
        return new Pago(rs.getObject("pago_id", UUID.class), rs.getObject("orden_id", UUID.class),
                rs.getObject("reserva_id", UUID.class), rs.getLong("monto_centavos"), rs.getString("moneda"),
                EstadoPago.valueOf(rs.getString("estado")), motivo == null ? null : MotivoRechazo.valueOf(motivo),
                aprobarEn == null ? null : aprobarEn.toInstant(),
                rs.getObject("creado_en", OffsetDateTime.class).toInstant());
    }
}
