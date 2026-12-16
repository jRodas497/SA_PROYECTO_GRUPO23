package ticketera.inventario.adaptador.persistencia;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.aplicacion.ExpirarReservas;
import ticketera.inventario.aplicacion.ReservasConGancho;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.Reserva;
import ticketera.plataforma.configuracion.MigracionesPorModulo;

/** ExpiracionJdbcTest comprueba la expiración sobre PostgreSQL real cuando una reserva falla y cuando hay dos a la vez */
@Testcontainers(disabledWithoutDocker = true)
class ExpiracionJdbcTest {

    /** POSTGRES es una base propia, porque la expiración recorre todas las reservas que encuentra */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** AHORA es el instante fijo del reloj de la expiración */
    private static final Instant AHORA = Instant.parse("2027-01-15T18:00:00Z");

    /** EVENTO es el evento de los asientos de la prueba */
    private static final String EVENTO = "evento-expiracion";

    private static HikariDataSource fuente;
    private static JdbcClient jdbc;
    private static AsientosJdbc asientos;
    private static ReservasJdbc reservas;
    private static OutboxJdbc outbox;
    private static TransaccionesJdbc transacciones;

    /** arrancar crea el esquema, lo migra y arma los adaptadores */
    @BeforeAll
    static void arrancar() {
        fuente = new HikariDataSource();
        fuente.setJdbcUrl(POSTGRES.getJdbcUrl());
        fuente.setUsername(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        jdbc = JdbcClient.create(fuente);
        jdbc.sql("CREATE SCHEMA inventario").update();
        new MigracionesPorModulo(List.of("inventario")).migrar(fuente);
        asientos = new AsientosJdbc(jdbc);
        reservas = new ReservasJdbc(jdbc);
        outbox = new OutboxJdbc(jdbc, () -> null);
        transacciones = new TransaccionesJdbc(new DataSourceTransactionManager(fuente));
    }

    /** detener cierra las conexiones */
    @AfterAll
    static void detener() {
        fuente.close();
    }

    /** vaciar deja las tablas sin filas antes de cada prueba */
    @BeforeEach
    void vaciar() {
        jdbc.sql("TRUNCATE inventario.asientos_evento, inventario.reservas, inventario.outbox").update();
    }

    /** unaReservaQueFallaNoDetieneALasDemas verifica que la suya se deshace entera y las otras expiran */
    @Test
    void unaReservaQueFallaNoDetieneALasDemas() {
        List<Reserva> vencidas = reservasVencidas(3);
        UUID rota = vencidas.getFirst().reservaId();
        PublicadorEventos publicador = evento -> {
            if (evento.reservaId().equals(rota)) {
                throw new IllegalStateException("no se puede registrar el evento");
            }
            outbox.registrar(evento);
        };

        int expiradas = expiracion(reservas, publicador).ejecutar();

        assertThat(expiradas).isEqualTo(2);
        assertThat(estado(vencidas.get(0))).isEqualTo(EstadoReserva.ACTIVA);
        assertThat(estadoDelAsiento(vencidas.get(0))).isEqualTo(EstadoAsiento.RESERVADO);
        assertThat(estado(vencidas.get(1))).isEqualTo(EstadoReserva.EXPIRADA);
        assertThat(estado(vencidas.get(2))).isEqualTo(EstadoReserva.EXPIRADA);
        assertThat(clavesExpiradas()).containsExactlyInAnyOrder(
                vencidas.get(1).reservaId().toString(), vencidas.get(2).reservaId().toString());
    }

    /** dosExpiracionesSimultaneasDejanUnSoloReservaExpirada obliga a las dos a leer el mismo lote antes de expirar */
    @Test
    void dosExpiracionesSimultaneasDejanUnSoloReservaExpirada() throws Exception {
        List<Reserva> vencidas = reservasVencidas(20);
        CyclicBarrier ambasConElLote = new CyclicBarrier(2);
        ExecutorService hilos = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> pasadas = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                ReservasConGancho replica = new ReservasConGancho(reservas);
                replica.despuesDeBuscarVencidas = () -> esperar(ambasConElLote);
                pasadas.add(hilos.submit(() -> expiracion(replica, outbox).ejecutar()));
            }

            int total = pasadas.get(0).get(30, TimeUnit.SECONDS) + pasadas.get(1).get(30, TimeUnit.SECONDS);

            assertThat(total).isEqualTo(20);
            assertThat(clavesExpiradas()).containsExactlyInAnyOrderElementsOf(
                    vencidas.stream().map(reserva -> reserva.reservaId().toString()).toList());
        } finally {
            hilos.shutdownNow();
        }
    }

    /** reservasVencidas crea reservas de una hora atrás, de la más antigua a la más nueva, cada una con su asiento */
    private static List<Reserva> reservasVencidas(int cantidad) {
        List<Reserva> creadas = new ArrayList<>();
        for (int i = 0; i < cantidad; i++) {
            String asientoId = "asiento-" + i;
            asientos.insertarSiNoExisten(List.of(new AsientoEvento(EVENTO, asientoId, "zona-1", "General", "A", i + 1,
                    EstadoAsiento.DISPONIBLE, null)));
            Reserva reserva = Reserva.nueva(UUID.randomUUID(), "comprador-" + i, "solicitud-" + i, EVENTO, asientoId,
                    "zona-1", AHORA.minus(Duration.ofHours(1)).plusSeconds(i));
            reservas.insertar(reserva);
            asientos.reservarSiDisponible(EVENTO, asientoId, reserva.reservaId());
            creadas.add(reserva);
        }
        return creadas;
    }

    /** expiracion arma el caso de uso con el reloj fijo y los colaboradores recibidos */
    private static ExpirarReservas expiracion(
            ticketera.inventario.aplicacion.puertos.RepositorioReservas repositorio, PublicadorEventos publicador) {
        return new ExpirarReservas(asientos, repositorio, publicador, transacciones,
                Clock.fixed(AHORA, ZoneOffset.UTC));
    }

    /** esperar detiene el hilo hasta que la otra expiración llegue al mismo punto */
    private static void esperar(CyclicBarrier barrera) {
        try {
            barrera.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException | BrokenBarrierException | TimeoutException falla) {
            throw new IllegalStateException("La otra expiración no llegó", falla);
        }
    }

    /** estado devuelve el estado guardado de la reserva */
    private static EstadoReserva estado(Reserva reserva) {
        return reservas.buscar(reserva.reservaId()).orElseThrow().estado();
    }

    /** estadoDelAsiento devuelve el estado guardado del asiento de la reserva */
    private static EstadoAsiento estadoDelAsiento(Reserva reserva) {
        return asientos.buscar(EVENTO, reserva.asientoId()).orElseThrow().estado();
    }

    /** clavesExpiradas devuelve el reservaId de cada ReservaExpirada guardada en la Outbox, con repeticiones */
    private static List<String> clavesExpiradas() {
        return jdbc.sql("SELECT clave FROM inventario.outbox WHERE tipo_evento = 'ReservaExpirada'")
                .query(String.class)
                .list();
    }
}
