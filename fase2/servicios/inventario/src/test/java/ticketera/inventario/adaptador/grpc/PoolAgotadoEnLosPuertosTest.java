package ticketera.inventario.adaptador.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.ReservasJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerReservaVigenteRequest;

/** PoolAgotadoEnLosPuertosTest agota un pool real de una conexión y mira qué recibe el cliente en cada puerto */
@Testcontainers(disabledWithoutDocker = true)
class PoolAgotadoEnLosPuertosTest {

    /** POSTGRES es la base real de la prueba; el esquema no se migra porque el pool falla antes de leer */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    private HikariDataSource fuente;
    private Server publico;
    private Server interno;
    private ManagedChannel canalPublico;
    private ManagedChannel canalInterno;

    /** abrir crea un pool de una conexión con un segundo de espera y publica los dos servicios sobre él */
    @BeforeEach
    void abrir() throws IOException {
        fuente = new HikariDataSource();
        fuente.setJdbcUrl(POSTGRES.getJdbcUrl());
        fuente.setUsername(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        fuente.setMaximumPoolSize(1);
        fuente.setConnectionTimeout(1000);
        JdbcClient jdbc = JdbcClient.create(fuente);
        AsientosJdbc asientos = new AsientosJdbc(jdbc);
        TransaccionesJdbc transacciones = new TransaccionesJdbc(new DataSourceTransactionManager(fuente));
        GestionReservas gestion =
                new GestionReservas(asientos, new ReservasJdbc(jdbc), transacciones, Clock.systemUTC());
        String nombre = "pool-" + UUID.randomUUID();
        publico = InProcessServerBuilder.forName(nombre + "-publico").directExecutor()
                .addService(new ServicioDeInventario(new ConsultarDisponibilidad(asientos), null)).build().start();
        interno = InProcessServerBuilder.forName(nombre + "-interno").directExecutor()
                .addService(new ServicioDeInventarioInterno(gestion)).build().start();
        canalPublico = InProcessChannelBuilder.forName(nombre + "-publico").directExecutor().build();
        canalInterno = InProcessChannelBuilder.forName(nombre + "-interno").directExecutor().build();
    }

    /** cerrar apaga los canales, los servidores y el pool */
    @AfterEach
    void cerrar() {
        canalPublico.shutdownNow();
        canalInterno.shutdownNow();
        publico.shutdownNow();
        interno.shutdownNow();
        fuente.close();
    }

    /** conElPoolAgotadoElPuertoPublicoRespondeSaturado verifica la consulta de disponibilidad */
    @Test
    void conElPoolAgotadoElPuertoPublicoRespondeSaturado() throws SQLException {
        try (Connection ocupada = fuente.getConnection()) {
            StatusRuntimeException falla = catchThrowableOfType(StatusRuntimeException.class,
                    () -> InventarioServiceGrpc.newBlockingStub(canalPublico).obtenerDisponibilidad(
                            ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento").build()));

            verificarSaturado(falla);
        }
    }

    /** conElPoolAgotadoElPuertoInternoRespondeSaturadoEnLasTresOperaciones verifica obtener, confirmar y liberar */
    @Test
    void conElPoolAgotadoElPuertoInternoRespondeSaturadoEnLasTresOperaciones() throws SQLException {
        var cliente = InventarioInternoServiceGrpc.newBlockingStub(canalInterno);
        String reserva = UUID.randomUUID().toString();
        try (Connection ocupada = fuente.getConnection()) {
            verificarSaturado(catchThrowableOfType(StatusRuntimeException.class, () -> cliente.obtenerReservaVigente(
                    ObtenerReservaVigenteRequest.newBuilder().setReservaId(reserva).setCompradorId("comprador")
                            .build())));
            verificarSaturado(catchThrowableOfType(StatusRuntimeException.class, () -> cliente.confirmarReserva(
                    ConfirmarReservaRequest.newBuilder().setReservaId(reserva)
                            .setOrdenId(UUID.randomUUID().toString()).build())));
            verificarSaturado(catchThrowableOfType(StatusRuntimeException.class, () -> cliente.liberarReserva(
                    LiberarReservaRequest.newBuilder().setReservaId(reserva).build())));
        }
    }

    /** conElPoolLibreUnaFallaDeSentenciaSigueSiendoErrorInterno verifica que sin pool agotado nada cambia */
    @Test
    void conElPoolLibreUnaFallaDeSentenciaSigueSiendoErrorInterno() {
        StatusRuntimeException falla = catchThrowableOfType(StatusRuntimeException.class,
                () -> InventarioServiceGrpc.newBlockingStub(canalPublico).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .obtenerDisponibilidad(
                                ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento").build()));

        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(razonDe(falla)).isEqualTo("ERROR_INTERNO");
    }

    /** verificarSaturado comprueba el código y la razón de una respuesta por pool agotado */
    private static void verificarSaturado(StatusRuntimeException falla) {
        assertThat(falla).isNotNull();
        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(razonDe(falla)).isEqualTo("INVENTARIO_SATURADO");
    }

    /** razonDe extrae la razón del ErrorInfo de una respuesta de error */
    private static String razonDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetails(0).unpack(ErrorInfo.class).getReason();
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
    }
}
