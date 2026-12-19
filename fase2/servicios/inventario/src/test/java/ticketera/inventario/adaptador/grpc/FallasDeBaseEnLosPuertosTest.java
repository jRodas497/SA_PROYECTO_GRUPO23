package ticketera.inventario.adaptador.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import java.io.IOException;
import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerReservaVigenteRequest;

/** FallasDeBaseEnLosPuertosTest comprueba que cada falla de base responde igual por el puerto público y el interno */
class FallasDeBaseEnLosPuertosTest {

    private Server servidor;
    private ManagedChannel canal;

    /** cerrar apaga el canal y el servidor de la prueba */
    @AfterEach
    void cerrar() {
        if (canal != null) {
            canal.shutdownNow();
        }
        if (servidor != null) {
            servidor.shutdownNow();
        }
    }

    /** casos lista cada falla con el código y la razón que debe recibir el cliente */
    static Stream<Arguments> casos() {
        Supplier<RuntimeException> poolAgotado = () -> new CannotCreateTransactionException("sin transacción",
                new SQLTransientConnectionException("Connection is not available, request timed out after 1000ms"));
        Supplier<RuntimeException> poolSinTransaccion = () -> new CannotGetJdbcConnectionException("sin conexión",
                new SQLTransientConnectionException("Connection is not available, request timed out after 1000ms"));
        Supplier<RuntimeException> poolConBaseCaida = () -> new CannotGetJdbcConnectionException("sin conexión",
                new SQLTransientConnectionException("Connection is not available",
                        new ConnectException("Connection refused")));
        Supplier<RuntimeException> conexionPerdida = () ->
                new IllegalStateException(new SQLException("perdida", "08006"));
        Supplier<RuntimeException> sentenciaInvalida = () -> new BadSqlGrammarException("consulta", "SELECT x",
                new SQLException("no existe la relación", "42P01"));
        Supplier<RuntimeException> restriccion = () ->
                new IllegalStateException(new SQLException("duplicado", "23505"));
        Supplier<RuntimeException> transitoriaDistinta = () ->
                new IllegalStateException(new SQLTransientException("serialización", "40001"));
        Supplier<RuntimeException> sinCausa = () -> new IllegalStateException("falla cualquiera");
        return Stream.of(
                Arguments.of("pool agotado en una transacción", poolAgotado,
                        Status.Code.RESOURCE_EXHAUSTED, "INVENTARIO_SATURADO"),
                Arguments.of("pool agotado sin transacción", poolSinTransaccion,
                        Status.Code.RESOURCE_EXHAUSTED, "INVENTARIO_SATURADO"),
                Arguments.of("pool agotado con la base caída", poolConBaseCaida,
                        Status.Code.UNAVAILABLE, "BASE_NO_DISPONIBLE"),
                Arguments.of("conexión perdida", conexionPerdida,
                        Status.Code.UNAVAILABLE, "BASE_NO_DISPONIBLE"),
                Arguments.of("sentencia inválida", sentenciaInvalida, Status.Code.INTERNAL, "ERROR_INTERNO"),
                Arguments.of("restricción violada", restriccion, Status.Code.INTERNAL, "ERROR_INTERNO"),
                Arguments.of("transitoria que no es del pool", transitoriaDistinta,
                        Status.Code.INTERNAL, "ERROR_INTERNO"),
                Arguments.of("falla sin relación con la base", sinCausa, Status.Code.INTERNAL, "ERROR_INTERNO"));
    }

    /** elPuertoPublicoTraduceCadaFalla verifica ObtenerDisponibilidad con cada causa */
    @ParameterizedTest(name = "{0}")
    @MethodSource("casos")
    void elPuertoPublicoTraduceCadaFalla(String nombre, Supplier<RuntimeException> falla, Status.Code codigo,
            String razon) throws IOException {
        ConsultarDisponibilidad consulta = new ConsultarDisponibilidad(null) {
            /** asientos lanza la falla del caso */
            @Override
            public List<AsientoEvento> asientos(String eventoId) {
                throw falla.get();
            }
        };
        abrir(new ServicioDeInventario(consulta, null));

        StatusRuntimeException recibida = catchThrowableOfType(StatusRuntimeException.class,
                () -> InventarioServiceGrpc.newBlockingStub(canal).obtenerDisponibilidad(
                        ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento").build()));

        verificar(recibida, codigo, razon);
    }

    /** elPuertoInternoTraduceCadaFallaEnLasTresOperaciones verifica obtener, confirmar y liberar con cada causa */
    @ParameterizedTest(name = "{0}")
    @MethodSource("casos")
    void elPuertoInternoTraduceCadaFallaEnLasTresOperaciones(String nombre, Supplier<RuntimeException> falla,
            Status.Code codigo, String razon) throws IOException {
        GestionReservas gestion = new GestionReservas(null, null, null, Clock.systemUTC()) {
            /** obtenerVigente lanza la falla del caso */
            @Override
            public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
                throw falla.get();
            }

            /** confirmar lanza la falla del caso */
            @Override
            public ResultadoConfirmacion confirmar(UUID reservaId, UUID ordenId) {
                throw falla.get();
            }

            /** liberar lanza la falla del caso */
            @Override
            public ResultadoLiberacion liberar(UUID reservaId) {
                throw falla.get();
            }
        };
        abrir(new ServicioDeInventarioInterno(gestion));
        var cliente = InventarioInternoServiceGrpc.newBlockingStub(canal);
        String reserva = UUID.randomUUID().toString();

        verificar(catchThrowableOfType(StatusRuntimeException.class, () -> cliente.obtenerReservaVigente(
                ObtenerReservaVigenteRequest.newBuilder().setReservaId(reserva).setCompradorId("comprador").build())),
                codigo, razon);
        verificar(catchThrowableOfType(StatusRuntimeException.class, () -> cliente.confirmarReserva(
                ConfirmarReservaRequest.newBuilder()
                        .setReservaId(reserva).setOrdenId(UUID.randomUUID().toString()).build())), codigo, razon);
        verificar(catchThrowableOfType(StatusRuntimeException.class, () -> cliente.liberarReserva(
                LiberarReservaRequest.newBuilder().setReservaId(reserva).build())), codigo, razon);
    }

    /** abrir levanta el servicio en un servidor en proceso y abre un canal hacia él */
    private void abrir(BindableService servicio) throws IOException {
        String nombre = "fallas-" + UUID.randomUUID();
        servidor = InProcessServerBuilder.forName(nombre).directExecutor().addService(servicio).build().start();
        canal = InProcessChannelBuilder.forName(nombre).directExecutor().build();
    }

    /** verificar comprueba el código y la razón de la respuesta de error */
    private static void verificar(StatusRuntimeException recibida, Status.Code codigo, String razon) {
        assertThat(recibida).isNotNull();
        assertThat(recibida.getStatus().getCode()).isEqualTo(codigo);
        try {
            assertThat(StatusProto.fromThrowable(recibida).getDetails(0).unpack(ErrorInfo.class).getReason())
                    .isEqualTo(razon);
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
    }
}
