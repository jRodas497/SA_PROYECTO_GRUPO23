package ticketera.plataforma.auditoria;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.OutboxJdbc;
import ticketera.inventario.adaptador.persistencia.ReservasJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.aplicacion.DistribucionDeEventos;
import ticketera.inventario.aplicacion.ExpirarReservas;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento;

/** AuditoriaSobreventaTest mete cada error a propósito, dentro de una transacción que se deshace, y exige que aparezca */
@Testcontainers(disabledWithoutDocker = true)
class AuditoriaSobreventaTest {

    /** POSTGRES es la base real de la prueba */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** ORDEN es la orden a la que queda vendido el asiento confirmado */
    private static final UUID ORDEN = UUID.randomUUID();

    private static HikariDataSource fuente;
    private static String reservado;
    private static String vendido;
    private static String liberado;
    private static String libre;
    private static UUID reservaActiva;
    private static UUID reservaConfirmada;
    private static UUID reservaLiberada;

    /** preparar deja datos sanos con las cuatro clases de reserva usando los casos de uso reales */
    @BeforeAll
    static void preparar() {
        fuente = Auditoria.migrada(POSTGRES, 4);
        JdbcClient jdbc = JdbcClient.create(fuente);
        AsientosJdbc asientos = new AsientosJdbc(jdbc);
        ReservasJdbc reservas = new ReservasJdbc(jdbc);
        OutboxJdbc outbox = new OutboxJdbc(jdbc);
        TransaccionesJdbc transacciones = new TransaccionesJdbc(new DataSourceTransactionManager(fuente));
        DistribucionDeEventos.Evento evento = DistribucionDeEventos.EVENTOS.getLast();
        List<DatosAsiento> datos = evento.asientos();
        new InicializarAsientos(asientos, transacciones).ejecutar(evento.eventoId(), datos);

        reservado = datos.get(0).asientoId();
        vendido = datos.get(1).asientoId();
        liberado = datos.get(2).asientoId();
        String expirado = datos.get(3).asientoId();
        libre = datos.get(4).asientoId();

        Clock ahora = Clock.systemUTC();
        ReservarAsiento reservar = new ReservarAsiento(asientos, reservas, outbox, transacciones, ahora);
        GestionReservas gestion = new GestionReservas(asientos, reservas, transacciones, ahora);
        reservaActiva = reservar.ejecutar(solicitud(evento, reservado, "1")).reservaId();
        reservaConfirmada = reservar.ejecutar(solicitud(evento, vendido, "2")).reservaId();
        reservaLiberada = reservar.ejecutar(solicitud(evento, liberado, "3")).reservaId();
        gestion.confirmar(reservaConfirmada, ORDEN);
        gestion.liberar(reservaLiberada);
        new ReservarAsiento(asientos, reservas, outbox, transacciones, Clock.offset(ahora, Duration.ofMinutes(-20)))
                .ejecutar(solicitud(evento, expirado, "4"));
        new ExpirarReservas(asientos, reservas, outbox, transacciones, ahora).ejecutar();
    }

    /** cerrar libera las conexiones */
    @AfterAll
    static void cerrar() {
        fuente.close();
    }

    /** losDatosSanosNoDejanFilas verifica que ningún estado válido se reporta */
    @Test
    void losDatosSanosNoDejanFilas() throws Exception {
        assertThat(JdbcClient.create(fuente).sql("SELECT estado FROM inventario.reservas ORDER BY estado")
                .query(String.class).list())
                .containsExactly("ACTIVA", "CONFIRMADA", "EXPIRADA", "LIBERADA");
        assertThat(auditarDespuesDe()).isEmpty();
    }

    /** dosReservasVivasDelMismoAsientoAparecen quita el índice que lo impide e inserta una segunda reserva */
    @Test
    void dosReservasVivasDelMismoAsientoAparecen() throws Exception {
        assertThat(auditarDespuesDe(
                "DROP INDEX inventario.una_reserva_viva_por_asiento",
                "INSERT INTO inventario.reservas (reserva_id, comprador_id, request_id, evento_id, asiento_id, zona_id,"
                        + " estado, creada_en, expires_at, actualizada_en)"
                        + " SELECT gen_random_uuid(), 'intruso', 'otra', evento_id, asiento_id, zona_id, 'ACTIVA',"
                        + " creada_en, expires_at, actualizada_en FROM inventario.reservas"
                        + " WHERE reserva_id = '" + reservaConfirmada + "'"))
                .containsExactlyInAnyOrder("DOS_RESERVAS_VIVAS " + vendido, "ACTIVA_SIN_RESERVADO " + vendido);
    }

    /** unVendidoSinReservaConfirmadaAparece marca como vendido un asiento que solo está reservado */
    @Test
    void unVendidoSinReservaConfirmadaAparece() throws Exception {
        assertThat(auditarDespuesDe(cambiarAsiento(reservado, "VENDIDO", reservaActiva)))
                .containsExactlyInAnyOrder("VENDIDO_SIN_CONFIRMADA " + reservado, "ACTIVA_SIN_RESERVADO " + reservado);
    }

    /** unVendidoConLaReservaDeOtroAsientoAparece usa algo que las llaves de la base sí permiten */
    @Test
    void unVendidoConLaReservaDeOtroAsientoAparece() throws Exception {
        assertThat(auditarDespuesDe(cambiarAsiento(libre, "VENDIDO", reservaConfirmada)))
                .containsExactly("VENDIDO_SIN_CONFIRMADA " + libre);
    }

    /** unReservadoSinReservaActivaAparece apunta un asiento libre a una reserva ya liberada */
    @Test
    void unReservadoSinReservaActivaAparece() throws Exception {
        assertThat(auditarDespuesDe(cambiarAsiento(liberado, "RESERVADO", reservaLiberada)))
                .containsExactly("RESERVADO_SIN_ACTIVA " + liberado);
    }

    /** unaConfirmadaConElAsientoLibreAparece deja disponible un asiento ya vendido */
    @Test
    void unaConfirmadaConElAsientoLibreAparece() throws Exception {
        assertThat(auditarDespuesDe(cambiarAsiento(vendido, "DISPONIBLE", null)))
                .containsExactly("CONFIRMADA_SIN_VENDIDO " + vendido);
    }

    /** unaActivaConElAsientoLibreAparece deja disponible un asiento reservado */
    @Test
    void unaActivaConElAsientoLibreAparece() throws Exception {
        assertThat(auditarDespuesDe(cambiarAsiento(reservado, "DISPONIBLE", null)))
                .containsExactly("ACTIVA_SIN_RESERVADO " + reservado);
    }

    /** unaOrdenEnDosReservasConfirmadasAparece vende un segundo asiento a la misma orden */
    @Test
    void unaOrdenEnDosReservasConfirmadasAparece() throws Exception {
        assertThat(auditarDespuesDe(
                "UPDATE inventario.reservas SET estado = 'CONFIRMADA', orden_id = '" + ORDEN + "'"
                        + " WHERE reserva_id = '" + reservaActiva + "'",
                cambiarAsiento(reservado, "VENDIDO", reservaActiva)))
                .containsExactlyInAnyOrder("ORDEN_REPETIDA " + reservado, "ORDEN_REPETIDA " + vendido);
    }

    /** solicitud arma el pedido de un comprador distinto por cada número */
    private static ReservarAsiento.Solicitud solicitud(
            DistribucionDeEventos.Evento evento, String asientoId, String numero) {
        return new ReservarAsiento.Solicitud("comprador-" + numero, evento.eventoId(), asientoId, "solicitud-" + numero);
    }

    /** cambiarAsiento arma la sentencia que fuerza el estado y la reserva de un asiento de la final */
    private static String cambiarAsiento(String asientoId, String estado, UUID reservaId) {
        return "UPDATE inventario.asientos_evento SET estado = '" + estado + "', reserva_id = "
                + (reservaId == null ? "NULL" : "'" + reservaId + "'")
                + " WHERE evento_id = '" + DistribucionDeEventos.EVENTOS.getLast().eventoId() + "'"
                + " AND asiento_id = '" + asientoId + "'";
    }

    /** auditarDespuesDe corre las sentencias y la auditoría en una transacción, y después la deshace */
    private static List<String> auditarDespuesDe(String... sentencias) throws SQLException, IOException {
        try (Connection conexion = fuente.getConnection()) {
            conexion.setAutoCommit(false);
            try (Statement sentencia = conexion.createStatement()) {
                for (String sql : sentencias) {
                    sentencia.execute(sql);
                }
                return Auditoria.filas(conexion);
            } finally {
                conexion.rollback();
            }
        }
    }
}
