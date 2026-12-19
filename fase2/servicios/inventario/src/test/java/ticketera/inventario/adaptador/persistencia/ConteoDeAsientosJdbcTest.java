package ticketera.inventario.adaptador.persistencia;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.aplicacion.puertos.ConteoDeAsientos.ConteoPorEvento;
import ticketera.plataforma.configuracion.MigracionesPorModulo;

/** ConteoDeAsientosJdbcTest ejecuta la consulta agrupada sobre PostgreSQL real y afirma los conteos exactos */
@Testcontainers(disabledWithoutDocker = true)
class ConteoDeAsientosJdbcTest {

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    private static final Instant AHORA = Instant.parse("2027-01-15T18:00:00Z");

    private static HikariDataSource fuente;
    private static JdbcClient jdbc;
    private static ConteoDeAsientosJdbc conteo;

    /** arrancar crea el esquema, lo migra y arma el adaptador */
    @BeforeAll
    static void arrancar() {
        fuente = new HikariDataSource();
        fuente.setJdbcUrl(POSTGRES.getJdbcUrl());
        fuente.setUsername(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        jdbc = JdbcClient.create(fuente);
        jdbc.sql("CREATE SCHEMA inventario").update();
        new MigracionesPorModulo(List.of("inventario")).migrar(fuente);
        conteo = new ConteoDeAsientosJdbc(jdbc);
    }

    /** detener cierra las conexiones */
    @AfterAll
    static void detener() {
        fuente.close();
    }

    /** vaciar deja las tablas sin filas para que cada prueba cuente solo lo suyo */
    @BeforeEach
    void vaciar() {
        jdbc.sql("TRUNCATE inventario.reservas, inventario.asientos_evento").update();
    }

    /** unaBaseSinAsientosNoDevuelveEventos verifica el resultado vacío */
    @Test
    void unaBaseSinAsientosNoDevuelveEventos() {
        assertThat(conteo.porEvento(AHORA)).isEmpty();
    }

    /** losAsientosDisponiblesSeCuentanPorEvento verifica los disponibles de dos eventos distintos */
    @Test
    void losAsientosDisponiblesSeCuentanPorEvento() {
        disponibles("e1", 3);
        disponibles("e2", 5);

        assertThat(conteo.porEvento(AHORA))
                .containsOnlyKeys("e1", "e2")
                .containsEntry("e1", new ConteoPorEvento(3, 0))
                .containsEntry("e2", new ConteoPorEvento(5, 0));
    }

    /** lasReservasActivasVigentesSonReservadasYNoDisponibles verifica el cruce con la reserva */
    @Test
    void lasReservasActivasVigentesSonReservadasYNoDisponibles() {
        disponibles("e1", 2);
        reservado("e1", "R-1", "ACTIVA", AHORA.plus(Duration.ofMinutes(5)));
        reservado("e1", "R-2", "ACTIVA", AHORA.plus(Duration.ofSeconds(1)));

        assertThat(conteo.porEvento(AHORA)).containsOnly(Map.entry("e1", new ConteoPorEvento(2, 2)));
    }

    /** unaReservaVencidaSinLiberarNoCuentaEnNingunaSerie verifica el evento que solo tiene esa reserva */
    @Test
    void unaReservaVencidaSinLiberarNoCuentaEnNingunaSerie() {
        reservado("e1", "R-1", "ACTIVA", AHORA.minus(Duration.ofMinutes(1)));

        assertThat(conteo.porEvento(AHORA)).containsOnly(Map.entry("e1", new ConteoPorEvento(0, 0)));
    }

    /** laVigenciaSeComparaConElInstanteRecibido verifica que expira justo en el instante y no antes */
    @Test
    void laVigenciaSeComparaConElInstanteRecibido() {
        Instant vence = AHORA.plus(Duration.ofMinutes(10));
        reservado("e1", "R-1", "ACTIVA", vence);

        assertThat(conteo.porEvento(vence.minusMillis(1)).get("e1")).isEqualTo(new ConteoPorEvento(0, 1));
        assertThat(conteo.porEvento(vence).get("e1")).isEqualTo(new ConteoPorEvento(0, 0));
        assertThat(conteo.porEvento(vence.plusMillis(1)).get("e1")).isEqualTo(new ConteoPorEvento(0, 0));
    }

    /** lasReservasConfirmadasYLiberadasNoSonReservadas verifica vendido, liberado y el evento solo vendido */
    @Test
    void lasReservasConfirmadasYLiberadasNoSonReservadas() {
        vendido("e1", "V-1");
        vendido("solo-vendido", "V-1");
        liberado("e1", "L-1");
        reservado("e1", "R-1", "ACTIVA", AHORA.plus(Duration.ofMinutes(5)));

        assertThat(conteo.porEvento(AHORA))
                .containsOnlyKeys("e1")
                .containsEntry("e1", new ConteoPorEvento(1, 1));
    }

    /** unAsientoReservadoConReservaQueNoEstaActivaNoSeCuenta verifica que cuenta el estado de la reserva */
    @Test
    void unAsientoReservadoConReservaQueNoEstaActivaNoSeCuenta() {
        for (String estado : List.of("EXPIRADA", "LIBERADA")) {
            reservado("e-" + estado, "R-1", estado, AHORA.plus(Duration.ofMinutes(5)));
        }

        assertThat(conteo.porEvento(AHORA))
                .containsEntry("e-EXPIRADA", new ConteoPorEvento(0, 0))
                .containsEntry("e-LIBERADA", new ConteoPorEvento(0, 0));
    }

    /** variosEventosSeCuentanAlaVezSinMezclarse verifica una mezcla de estados en tres eventos */
    @Test
    void variosEventosSeCuentanAlaVezSinMezclarse() {
        disponibles("a", 4);
        reservado("a", "R-1", "ACTIVA", AHORA.plus(Duration.ofMinutes(1)));
        reservado("b", "R-1", "ACTIVA", AHORA.plus(Duration.ofMinutes(1)));
        reservado("b", "R-2", "ACTIVA", AHORA.minus(Duration.ofMinutes(1)));
        vendido("b", "V-1");
        disponibles("c", 1);
        vendido("d", "V-1");

        assertThat(conteo.porEvento(AHORA))
                .containsOnlyKeys("a", "b", "c")
                .containsEntry("a", new ConteoPorEvento(4, 1))
                .containsEntry("b", new ConteoPorEvento(0, 1))
                .containsEntry("c", new ConteoPorEvento(1, 0));
    }

    /** disponibles inserta la cantidad de asientos DISPONIBLE indicada */
    private static void disponibles(String evento, int cantidad) {
        for (int numero = 1; numero <= cantidad; numero++) {
            asiento(evento, "D-" + numero);
        }
    }

    /** reservado inserta un asiento RESERVADO por una reserva con el estado y el vencimiento indicados */
    private static void reservado(String evento, String asiento, String estado, Instant vence) {
        asiento(evento, asiento);
        UUID reserva = reserva(evento, asiento, estado, vence, null);
        jdbc.sql("UPDATE inventario.asientos_evento SET estado = 'RESERVADO', reserva_id = ?"
                + " WHERE evento_id = ? AND asiento_id = ?").params(reserva, evento, asiento).update();
    }

    /** vendido inserta un asiento VENDIDO con su reserva CONFIRMADA */
    private static void vendido(String evento, String asiento) {
        asiento(evento, asiento);
        UUID reserva = reserva(evento, asiento, "CONFIRMADA", AHORA.plus(Duration.ofMinutes(5)), UUID.randomUUID());
        jdbc.sql("UPDATE inventario.asientos_evento SET estado = 'VENDIDO', reserva_id = ?"
                + " WHERE evento_id = ? AND asiento_id = ?").params(reserva, evento, asiento).update();
    }

    /** liberado inserta un asiento DISPONIBLE que conserva una reserva LIBERADA en el historial */
    private static void liberado(String evento, String asiento) {
        asiento(evento, asiento);
        reserva(evento, asiento, "LIBERADA", AHORA.plus(Duration.ofMinutes(5)), null);
    }

    /** asiento inserta un asiento DISPONIBLE */
    private static void asiento(String evento, String asiento) {
        jdbc.sql("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)"
                + " VALUES (?, ?, 'zona-1', 'General', 'A', 1)").params(evento, asiento).update();
    }

    /** reserva inserta una reserva del asiento y devuelve su id */
    private static UUID reserva(String evento, String asiento, String estado, Instant vence, UUID orden) {
        UUID id = UUID.randomUUID();
        Instant creada = vence.minus(Duration.ofMinutes(10));
        jdbc.sql("INSERT INTO inventario.reservas (reserva_id, comprador_id, request_id, evento_id, asiento_id,"
                + " zona_id, estado, creada_en, expires_at, orden_id, actualizada_en)"
                + " VALUES (?, 'comprador-1', ?, ?, ?, 'zona-1', ?, ?, ?, ?, ?)")
                .params(id, id.toString(), evento, asiento, estado, Timestamp.from(creada),
                        Timestamp.from(vence), orden, Timestamp.from(creada))
                .update();
        return id;
    }
}
