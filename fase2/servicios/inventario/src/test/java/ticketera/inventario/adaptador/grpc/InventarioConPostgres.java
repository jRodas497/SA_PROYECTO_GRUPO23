package ticketera.inventario.adaptador.grpc;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.OutboxJdbc;
import ticketera.inventario.adaptador.persistencia.ReservasJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.Reserva;
import ticketera.plataforma.configuracion.MigracionesPorModulo;

/** InventarioConPostgres arma los casos de uso sobre un PostgreSQL real con el reloj fijo de los ejemplos del contrato */
final class InventarioConPostgres implements AutoCloseable {

    /** AHORA es el instante fijo del reloj, diez minutos antes del vencimiento de los ejemplos */
    static final Instant AHORA = Instant.parse("2027-01-15T18:00:00Z");

    /** EVENTO es el evento de ejemplo */
    static final String EVENTO = "28034012-fc1d-45dd-b034-1b324758f0dc";

    /** ZONA es la zona Palco de ejemplo */
    static final String ZONA = "b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d";

    /** ASIENTO es el asiento de ejemplo */
    static final String ASIENTO = "b681796d-f802-6bbd-6bd6-e80c50db6ed7";

    /** COMPRADOR es el comprador de ejemplo */
    static final String COMPRADOR = "55555555-5555-4555-8555-555555555555";

    private final HikariDataSource fuente = new HikariDataSource();
    final JdbcClient jdbc;
    final AsientosJdbc asientos;
    final ReservasJdbc reservas;
    final ConsultarDisponibilidad consultarDisponibilidad;
    final ReservarAsiento reservarAsiento;
    final GestionReservas gestionReservas;

    /** InventarioConPostgres crea el esquema como lo hace la plataforma, lo migra y arma los casos de uso */
    InventarioConPostgres(PostgreSQLContainer postgres) {
        fuente.setJdbcUrl(postgres.getJdbcUrl());
        fuente.setUsername(postgres.getUsername());
        fuente.setPassword(postgres.getPassword());
        jdbc = JdbcClient.create(fuente);
        jdbc.sql("CREATE SCHEMA IF NOT EXISTS inventario").update();
        new MigracionesPorModulo(List.of("inventario")).migrar(fuente);
        Clock reloj = Clock.fixed(AHORA, ZoneOffset.UTC);
        asientos = new AsientosJdbc(jdbc);
        reservas = new ReservasJdbc(jdbc);
        TransaccionesJdbc transacciones = new TransaccionesJdbc(new DataSourceTransactionManager(fuente));
        consultarDisponibilidad = new ConsultarDisponibilidad(asientos);
        reservarAsiento = new ReservarAsiento(asientos, reservas, new OutboxJdbc(jdbc, () -> null), transacciones, reloj);
        gestionReservas = new GestionReservas(asientos, reservas, transacciones, reloj);
    }

    /** reiniciar vacía las tablas y deja un solo asiento libre */
    void reiniciar() {
        jdbc.sql("TRUNCATE inventario.asientos_evento, inventario.reservas, inventario.outbox").update();
        asientos.insertarSiNoExisten(List.of(new AsientoEvento(EVENTO, ASIENTO, ZONA, "Palco", "1", 1,
                EstadoAsiento.DISPONIBLE, null)));
    }

    /** reservaActiva guarda una reserva del comprador de ejemplo creada en el instante indicado y ocupa el asiento */
    void reservaActiva(UUID reservaId, Instant creadaEn) {
        reservas.insertar(Reserva.nueva(reservaId, COMPRADOR, UUID.randomUUID().toString(),
                EVENTO, ASIENTO, ZONA, creadaEn));
        asientos.reservarSiDisponible(EVENTO, ASIENTO, reservaId);
    }

    /** estadoDelAsiento devuelve el estado actual del asiento de ejemplo */
    EstadoAsiento estadoDelAsiento() {
        return asientos.buscar(EVENTO, ASIENTO).orElseThrow().estado();
    }

    /** close cierra las conexiones */
    @Override
    public void close() {
        fuente.close();
    }

    /** razonDe extrae la razón del ErrorInfo de una respuesta de error */
    static String razonDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetails(0).unpack(ErrorInfo.class).getReason();
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
    }
}
