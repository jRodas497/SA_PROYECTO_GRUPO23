package ticketera.inventario.adaptador.persistencia;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.Reserva;

/**
 * Reservas en PostgreSQL. Confirmar, liberar y expirar son UPDATE condicionados a estado = 'ACTIVA':
 * si compiten, PostgreSQL deja ganar a uno solo. Las horas las pone el reloj de la aplicación, no now().
 */
public class ReservasJdbc implements RepositorioReservas {

    private static final String COLUMNAS = "reserva_id, comprador_id, request_id, evento_id, asiento_id, zona_id,"
            + " estado, creada_en, expires_at, orden_id";

    private final JdbcClient jdbc;

    public ReservasJdbc(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insertar(Reserva r) {
        try {
            jdbc.sql("INSERT INTO inventario.reservas (" + COLUMNAS + ", actualizada_en)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(r.reservaId(), r.compradorId(), r.requestId(), r.eventoId(), r.asientoId(), r.zonaId(),
                            r.estado().name(), utc(r.creadaEn()), utc(r.expiresAt()), r.ordenId(), utc(r.creadaEn()))
                    .update();
        } catch (DuplicateKeyException e) {
            boolean mismoRequest = String.valueOf(e.getMessage()).contains("reserva_por_solicitud");
            throw new ErrorInventario(mismoRequest ? Motivo.ARGUMENTO_INVALIDO : Motivo.ASIENTO_NO_DISPONIBLE,
                    mismoRequest ? "el requestId " + r.requestId() + " ya se usó"
                            : "el asiento " + r.asientoId() + " del evento " + r.eventoId() + " no está disponible");
        }
    }

    @Override
    public Optional<Reserva> buscar(UUID reservaId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM inventario.reservas WHERE reserva_id = ?")
                .param(reservaId).query(ReservasJdbc::leer).optional();
    }

    @Override
    public Optional<Reserva> buscarPorSolicitud(String compradorId, String requestId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM inventario.reservas WHERE comprador_id = ? AND request_id = ?")
                .params(compradorId, requestId).query(ReservasJdbc::leer).optional();
    }

    @Override
    public boolean confirmarSiVigente(UUID reservaId, UUID ordenId, Instant ahora) {
        return jdbc.sql("UPDATE inventario.reservas SET estado = 'CONFIRMADA', orden_id = ?, actualizada_en = ?"
                + " WHERE reserva_id = ? AND estado = 'ACTIVA' AND expires_at > ?")
                .params(ordenId, utc(ahora), reservaId, utc(ahora)).update() == 1;
    }

    @Override
    public boolean liberarSiActiva(UUID reservaId, Instant ahora) {
        return jdbc.sql("UPDATE inventario.reservas SET estado = 'LIBERADA', actualizada_en = ?"
                + " WHERE reserva_id = ? AND estado = 'ACTIVA'")
                .params(utc(ahora), reservaId).update() == 1;
    }

    @Override
    public boolean expirarSiVencida(UUID reservaId, Instant ahora) {
        return jdbc.sql("UPDATE inventario.reservas SET estado = 'EXPIRADA', actualizada_en = ?"
                + " WHERE reserva_id = ? AND estado = 'ACTIVA' AND expires_at <= ?")
                .params(utc(ahora), reservaId, utc(ahora)).update() == 1;
    }

    @Override
    public List<UUID> vencidas(Instant ahora, int limite) {
        return jdbc.sql("SELECT reserva_id FROM inventario.reservas WHERE estado = 'ACTIVA' AND expires_at <= ?"
                + " ORDER BY expires_at LIMIT ?")
                .params(utc(ahora), limite).query((rs, n) -> rs.getObject(1, UUID.class)).list();
    }

    static OffsetDateTime utc(Instant instante) {
        return instante == null ? null : instante.atOffset(ZoneOffset.UTC);
    }

    private static Reserva leer(ResultSet rs, int fila) throws SQLException {
        return new Reserva(rs.getObject("reserva_id", UUID.class), rs.getString("comprador_id"),
                rs.getString("request_id"), rs.getString("evento_id"), rs.getString("asiento_id"),
                rs.getString("zona_id"), EstadoReserva.valueOf(rs.getString("estado")),
                rs.getObject("creada_en", OffsetDateTime.class).toInstant(),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("orden_id", UUID.class));
    }
}
