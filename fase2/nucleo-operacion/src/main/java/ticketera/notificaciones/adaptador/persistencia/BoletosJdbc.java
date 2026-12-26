package ticketera.notificaciones.adaptador.persistencia;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.notificaciones.aplicacion.puertos.RegistroDeEntradas;
import ticketera.notificaciones.aplicacion.puertos.RepositorioBoletos;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.notificaciones.dominio.UsoDeBoleto;

/** Boletos en PostgreSQL. La unicidad la imponen las restricciones de la tabla, no una consulta previa */
public class BoletosJdbc implements RepositorioBoletos, RegistroDeEntradas {

    private static final String COLUMNAS =
            "boleto_id, orden_id, reserva_id, evento_id, asiento_id, comprador_id, codigo_qr, emitido_en";

    private final JdbcClient jdbc;

    public BoletosJdbc(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean insertarSiNoExiste(Boleto b, String imagenQr) {
        // ON CONFLICT sin columnas cubre las cuatro restricciones; si otra transacción está insertando lo mismo, espera su commit
        return jdbc.sql("INSERT INTO notificaciones.boletos (" + COLUMNAS + ", imagen_qr)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(b.boletoId(), b.ordenId(), b.reservaId(), b.eventoId(), b.asientoId(), b.compradorId(),
                        b.codigoQr(), b.emitidoEn().atOffset(ZoneOffset.UTC), imagenQr)
                .update() == 1;
    }

    @Override
    public Optional<Boleto> buscarPorOrden(UUID ordenId) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM notificaciones.boletos WHERE orden_id = ?")
                .param(ordenId).query(BoletosJdbc::leer).optional();
    }

    @Override
    public Optional<String> imagenQrDeOrden(UUID ordenId) {
        return jdbc.sql("SELECT imagen_qr FROM notificaciones.boletos WHERE orden_id = ?")
                .param(ordenId).query(String.class).optional();
    }

    @Override
    public Optional<Boleto> buscarPorCodigo(String codigoQr) {
        return jdbc.sql("SELECT " + COLUMNAS + " FROM notificaciones.boletos WHERE codigo_qr = ?")
                .param(codigoQr).query(BoletosJdbc::leer).optional();
    }

    @Override
    public boolean marcarUsado(UUID boletoId, UsoDeBoleto uso) {
        // Con dos escaneos a la vez, el segundo UPDATE espera el commit del primero, relee usado_en y no cambia nada
        return jdbc.sql("UPDATE notificaciones.boletos SET usado_en = ?, usado_por = ?, escaneo_id = ?"
                + " WHERE boleto_id = ? AND usado_en IS NULL")
                .params(uso.usadoEn().atOffset(ZoneOffset.UTC), uso.usadoPor(), uso.escaneoId(), boletoId)
                .update() == 1;
    }

    @Override
    public Optional<UsoDeBoleto> usoDe(UUID boletoId) {
        return jdbc.sql("SELECT usado_en, usado_por, escaneo_id FROM notificaciones.boletos"
                + " WHERE boleto_id = ? AND usado_en IS NOT NULL")
                .param(boletoId)
                .query((rs, fila) -> new UsoDeBoleto(rs.getObject("usado_en", OffsetDateTime.class).toInstant(),
                        rs.getString("usado_por"), rs.getObject("escaneo_id", UUID.class)))
                .optional();
    }

    private static Boleto leer(ResultSet rs, int fila) throws SQLException {
        return new Boleto(rs.getObject("boleto_id", UUID.class), rs.getObject("orden_id", UUID.class),
                rs.getObject("reserva_id", UUID.class), rs.getString("evento_id"), rs.getString("asiento_id"),
                rs.getString("comprador_id"), rs.getString("codigo_qr"),
                rs.getObject("emitido_en", OffsetDateTime.class).toInstant());
    }
}
