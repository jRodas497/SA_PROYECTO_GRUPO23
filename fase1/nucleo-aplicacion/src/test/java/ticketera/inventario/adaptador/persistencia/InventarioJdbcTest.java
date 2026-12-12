package ticketera.inventario.adaptador.persistencia;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.ExpirarReservas;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.GestionReservas.ResultadoConfirmacion;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.RelojControlable;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento.Solicitud;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.inventario.dominio.Reserva;

/** Las consultas condicionales, las restricciones y la Outbox de Inventario contra PostgreSQL real. */
@Testcontainers(disabledWithoutDocker = true)
class InventarioJdbcTest {

    private final JdbcClient jdbc = PostgresDePrueba.jdbc();
    private final AsientosJdbc asientos = new AsientosJdbc(jdbc);
    private final ReservasJdbc reservas = new ReservasJdbc(jdbc);
    private final TransaccionesJdbc transacciones = PostgresDePrueba.transacciones();
    private final RelojControlable reloj = new RelojControlable(Instant.parse("2026-12-12T20:00:00Z"));
    private final OutboxJdbc outbox = new OutboxJdbc(jdbc, () -> "corr-prueba");
    private final ReservarAsiento reservar = new ReservarAsiento(asientos, reservas, outbox, transacciones, reloj);
    private final GestionReservas gestion = new GestionReservas(asientos, reservas, transacciones, reloj);
    private final ExpirarReservas expirar = new ExpirarReservas(asientos, reservas, outbox, transacciones, reloj);
    private final String eventoId = "evento-" + UUID.randomUUID();

    @BeforeEach
    void estadio() {
        new InicializarAsientos(asientos, transacciones).ejecutar(eventoId, List.of(
                new DatosAsiento("A-1-1", "zona-a", "A", "1", 1),
                new DatosAsiento("B-1-1", "zona-b", "B", "1", 1)));
    }

    private String estado(String asientoId) {
        return jdbc.sql("SELECT estado || ' ' || coalesce(reserva_id::text, '-') FROM inventario.asientos_evento"
                + " WHERE evento_id = ? AND asiento_id = ?").params(eventoId, asientoId).query(String.class).single();
    }

    @Test
    void laSemillaEsIdempotenteYLaDisponibilidadSeCuentaPorZona() {
        assertThat(new InicializarAsientos(asientos, transacciones).ejecutar(eventoId,
                List.of(new DatosAsiento("A-1-1", "zona-a", "A", "1", 1)))).isZero();
        reservar.ejecutar(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1"));

        var consultar = new ConsultarDisponibilidad(asientos);
        assertThat(consultar.disponiblesPorZona(eventoId)).isEqualTo(Map.of("zona-a", 0L, "zona-b", 1L));
        assertThat(consultar.asientos(eventoId)).extracting(a -> a.asientoId()).containsExactly("A-1-1", "B-1-1");
    }

    @Test
    void laOutboxGuardaReservaCreadaConSuClaveYSuPayload() {
        Reserva r = reservar.ejecutar(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1"));

        var fila = jdbc.sql("SELECT id, topico, clave, correlation_id, publicado_en, payload::text FROM inventario.outbox"
                + " WHERE payload->>'reservaId' = ?").param(r.reservaId().toString())
                .query((rs, n) -> List.of(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        String.valueOf(rs.getObject(5)), rs.getString(6))).single();

        assertThat(fila.get(1)).isEqualTo(OutboxJdbc.TOPICO_RESERVA_CREADA);
        assertThat(fila.get(2)).isEqualTo(r.reservaId().toString());
        assertThat(fila.get(3)).isEqualTo("corr-prueba");
        assertThat(fila.get(4)).isEqualTo("null");
        assertThat(fila.get(5)).contains("\"eventId\": \"" + fila.get(0) + "\"", "\"zonaId\": \"zona-a\"",
                "\"expiresAt\": " + r.expiresAt().toEpochMilli());
    }

    @Test
    void siFallaElRegistroEnLaOutboxNoQuedaNadaReservado() {
        var sinOutbox = new ReservarAsiento(asientos, reservas, evento -> {
            throw new IllegalStateException("outbox no disponible");
        }, transacciones, reloj);

        assertThatThrownBy(() -> sinOutbox.ejecutar(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(estado("A-1-1")).isEqualTo("DISPONIBLE -");
        assertThat(reservas.buscarPorSolicitud("comprador-1-" + eventoId, "req-1")).isEmpty();
    }

    @Test
    void unaExpiracionAtrasadaNoLiberaLaReservaNuevaDelMismoAsiento() {
        Reserva vieja = reservar.ejecutar(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1"));
        reloj.avanzar(Duration.ofMinutes(10));
        assertThat(expirar.ejecutar()).isPositive();
        Reserva nueva = reservar.ejecutar(new Solicitud("comprador-2-" + eventoId, eventoId, "A-1-1", "req-2"));

        assertThat(asientos.liberarSiReservadoPor(eventoId, "A-1-1", vieja.reservaId())).isFalse();
        assertThat(estado("A-1-1")).isEqualTo("RESERVADO " + nueva.reservaId());
    }

    @Test
    void unPagoTardioNoVendeElAsientoDeUnaReservaExpirada() {
        Reserva r = reservar.ejecutar(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1"));
        reloj.avanzar(Duration.ofMinutes(10));
        expirar.ejecutar();

        assertThat(gestion.confirmar(r.reservaId(), UUID.randomUUID())).isEqualTo(ResultadoConfirmacion.NO_VIGENTE);
        assertThat(estado("A-1-1")).isEqualTo("DISPONIBLE -");
        assertThat(jdbc.sql("SELECT count(*) FROM inventario.outbox WHERE tipo_evento = 'ReservaExpirada'"
                + " AND payload->>'reservaId' = ?").param(r.reservaId().toString()).query(Long.class).single())
                .isEqualTo(1L);
    }

    @Test
    void confirmarVendeElAsientoEnLaMismaTransaccion() {
        Reserva r = reservar.ejecutar(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1"));
        UUID orden = UUID.randomUUID();

        assertThat(gestion.confirmar(r.reservaId(), orden)).isEqualTo(ResultadoConfirmacion.CONFIRMADA);
        assertThat(gestion.confirmar(r.reservaId(), orden)).isEqualTo(ResultadoConfirmacion.CONFIRMADA);
        assertThat(estado("A-1-1")).isEqualTo("VENDIDO " + r.reservaId());
        assertThat(reservas.buscar(r.reservaId()).orElseThrow().ordenId()).isEqualTo(orden);
    }

    @Test
    void laBaseDeDatosRechazaDosReservasVivasParaElMismoAsiento() {
        Reserva r = reservar.ejecutar(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1"));
        Reserva intrusa = Reserva.nueva(UUID.randomUUID(), "comprador-2-" + eventoId, "req-2", eventoId, "A-1-1", "zona-a",
                reloj.instant());

        // Segunda barrera: aunque un error de código saltara la actualización condicional, el índice único lo frena.
        assertThatThrownBy(() -> transacciones.ejecutar(() -> {
            reservas.insertar(intrusa);
            return null;
        })).isInstanceOf(ErrorInventario.class).extracting("motivo").isEqualTo(Motivo.ASIENTO_NO_DISPONIBLE);
        assertThatThrownBy(() -> jdbc.sql("UPDATE inventario.asientos_evento SET estado = 'DISPONIBLE'"
                + " WHERE evento_id = ? AND asiento_id = 'A-1-1'").param(eventoId).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("asiento_estado_coherente");
        assertThat(estado("A-1-1")).isEqualTo("RESERVADO " + r.reservaId());
    }
}
