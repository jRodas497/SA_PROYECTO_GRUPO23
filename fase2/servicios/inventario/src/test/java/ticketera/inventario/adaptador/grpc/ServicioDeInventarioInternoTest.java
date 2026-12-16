package ticketera.inventario.adaptador.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.AHORA;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.ASIENTO;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.COMPRADOR;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.EVENTO;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.ZONA;

import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacion;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioInternoServiceGrpc.InventarioInternoServiceBlockingStub;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.ObtenerReservaVigenteRequest;
import ticketera.v1.ObtenerReservaVigenteResponse;
import ticketera.v1.ResultadoConfirmacion;
import ticketera.v1.ResultadoLiberacion;

/** ServicioDeInventarioInternoTest llama a las tres operaciones por un puerto real, con los casos de uso sobre PostgreSQL */
@Testcontainers(disabledWithoutDocker = true)
class ServicioDeInventarioInternoTest {

    /** POSTGRES es la base real de la prueba */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** RESERVA es la reserva que usan las pruebas */
    private static final UUID RESERVA = UUID.fromString("20000000-0000-4000-8000-000000000001");

    /** ORDEN es la orden que compra la reserva */
    private static final UUID ORDEN = UUID.fromString("10000000-0000-4000-8000-000000000001");

    private static InventarioConPostgres inventario;
    private static ServidorInterno servidor;
    private static ManagedChannel canal;
    private static InventarioInternoServiceBlockingStub cliente;

    /** arrancar migra la base y levanta el servidor interno en un puerto libre */
    @BeforeAll
    static void arrancar() {
        inventario = new InventarioConPostgres(POSTGRES);
        servidor = new ServidorInterno(new InetSocketAddress("127.0.0.1", 0),
                ServerInterceptors.intercept(new ServicioDeInventarioInterno(inventario.gestionReservas),
                        new InterceptorDeCorrelacion()),
                Duration.ofSeconds(2));
        servidor.start();
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1", servidor.puerto(), InsecureChannelCredentials.create())
                .build();
        cliente = InventarioInternoServiceGrpc.newBlockingStub(canal);
    }

    /** detener cierra el canal, el servidor y la base */
    @AfterAll
    static void detener() {
        canal.shutdownNow();
        servidor.stop();
        inventario.close();
    }

    /** reiniciar deja un asiento libre antes de cada prueba */
    @BeforeEach
    void reiniciar() {
        inventario.reiniciar();
    }

    /** obtenerDevuelveLosDatosDeLaReservaVigente verifica cada campo de la respuesta */
    @Test
    void obtenerDevuelveLosDatosDeLaReservaVigente() {
        inventario.reservaActiva(RESERVA, AHORA);

        ObtenerReservaVigenteResponse respuesta = cliente.obtenerReservaVigente(consulta(RESERVA, COMPRADOR));

        assertThat(respuesta.getReservaId()).isEqualTo(RESERVA.toString());
        assertThat(respuesta.getEventoId()).isEqualTo(EVENTO);
        assertThat(respuesta.getAsientoId()).isEqualTo(ASIENTO);
        assertThat(respuesta.getZonaId()).isEqualTo(ZONA);
        assertThat(respuesta.getExpiresAt().getSeconds()).isEqualTo(AHORA.plusSeconds(600).getEpochSecond());
    }

    /** obtenerNoRevelaUnaReservaAjenaNiUnaInexistente verifica el mismo error en los dos casos */
    @Test
    void obtenerNoRevelaUnaReservaAjenaNiUnaInexistente() {
        inventario.reservaActiva(RESERVA, AHORA);

        exigirError(() -> cliente.obtenerReservaVigente(consulta(RESERVA, "otro-comprador")),
                Status.Code.NOT_FOUND, "NO_ENCONTRADO");
        exigirError(() -> cliente.obtenerReservaVigente(consulta(UUID.randomUUID(), COMPRADOR)),
                Status.Code.NOT_FOUND, "NO_ENCONTRADO");
    }

    /** obtenerRechazaUnaReservaVencida verifica la precondición de la reserva vigente */
    @Test
    void obtenerRechazaUnaReservaVencida() {
        inventario.reservaActiva(RESERVA, AHORA.minus(Duration.ofHours(1)));

        exigirError(() -> cliente.obtenerReservaVigente(consulta(RESERVA, COMPRADOR)),
                Status.Code.FAILED_PRECONDITION, "RESERVA_NO_VIGENTE");
    }

    /** confirmarVendeElAsientoYSeRepiteConLaMismaOrden verifica la idempotencia y la respuesta para otra orden */
    @Test
    void confirmarVendeElAsientoYSeRepiteConLaMismaOrden() {
        inventario.reservaActiva(RESERVA, AHORA);

        assertThat(confirmar(ORDEN)).isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA);
        assertThat(confirmar(ORDEN)).isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA);
        assertThat(confirmar(UUID.randomUUID())).isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_NO_VIGENTE);
        assertThat(inventario.estadoDelAsiento()).isEqualTo(EstadoAsiento.VENDIDO);
    }

    /** confirmarUnaReservaVencidaRespondeNoVigente verifica que no es un error y que el asiento no se vende */
    @Test
    void confirmarUnaReservaVencidaRespondeNoVigente() {
        inventario.reservaActiva(RESERVA, AHORA.minus(Duration.ofHours(1)));

        assertThat(confirmar(ORDEN)).isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_NO_VIGENTE);
        assertThat(inventario.estadoDelAsiento()).isEqualTo(EstadoAsiento.RESERVADO);
    }

    /** confirmarSinAsientoQueApunteALaReservaEsInternoYNoCambiaNada verifica que la transacción se deshace */
    @Test
    void confirmarSinAsientoQueApunteALaReservaEsInternoYNoCambiaNada() {
        inventario.reservaActiva(RESERVA, AHORA);
        inventario.asientos.liberarSiReservadoPor(EVENTO, ASIENTO, RESERVA);

        exigirError(() -> confirmar(ORDEN), Status.Code.INTERNAL, "TRANSICION_INVALIDA");
        assertThat(inventario.reservas.buscar(RESERVA).orElseThrow().estado()).isEqualTo(EstadoReserva.ACTIVA);
    }

    /** liberarDejaLibreElAsientoYLaSegundaVezYaEstabaLibre verifica los dos resultados normales */
    @Test
    void liberarDejaLibreElAsientoYLaSegundaVezYaEstabaLibre() {
        inventario.reservaActiva(RESERVA, AHORA);

        assertThat(liberar()).isEqualTo(ResultadoLiberacion.RESULTADO_LIBERACION_LIBERADA);
        assertThat(liberar()).isEqualTo(ResultadoLiberacion.RESULTADO_LIBERACION_YA_LIBRE);
        assertThat(inventario.estadoDelAsiento()).isEqualTo(EstadoAsiento.DISPONIBLE);
    }

    /** liberarUnaReservaVendidaEsInterno verifica la transición que el dominio no permite */
    @Test
    void liberarUnaReservaVendidaEsInterno() {
        inventario.reservaActiva(RESERVA, AHORA);
        confirmar(ORDEN);

        exigirError(() -> liberar(), Status.Code.INTERNAL, "TRANSICION_INVALIDA");
        assertThat(inventario.estadoDelAsiento()).isEqualTo(EstadoAsiento.VENDIDO);
    }

    /** confirmarYLiberarUnaReservaInexistenteRespondenNotFound verifica el error de las dos escrituras */
    @Test
    void confirmarYLiberarUnaReservaInexistenteRespondenNotFound() {
        exigirError(() -> confirmar(ORDEN), Status.Code.NOT_FOUND, "NO_ENCONTRADO");
        exigirError(() -> liberar(), Status.Code.NOT_FOUND, "NO_ENCONTRADO");
    }

    /** argumentosInvalidos enumera los campos vacíos, demasiado largos o que no son un identificador */
    static Stream<Arguments> argumentosInvalidos() {
        String reserva = RESERVA.toString();
        String orden = ORDEN.toString();
        return Stream.of(
                Arguments.of("obtener sin reserva", llamada(c -> c.obtenerReservaVigente(consulta("", COMPRADOR)))),
                Arguments.of("obtener con reserva ilegible",
                        llamada(c -> c.obtenerReservaVigente(consulta("no-es-uuid", COMPRADOR)))),
                Arguments.of("obtener sin comprador", llamada(c -> c.obtenerReservaVigente(consulta(reserva, "")))),
                Arguments.of("obtener con comprador largo",
                        llamada(c -> c.obtenerReservaVigente(consulta(reserva, "a".repeat(129))))),
                Arguments.of("confirmar sin reserva", llamada(c -> c.confirmarReserva(confirmacion("", orden)))),
                Arguments.of("confirmar sin orden", llamada(c -> c.confirmarReserva(confirmacion(reserva, "")))),
                Arguments.of("confirmar con orden ilegible",
                        llamada(c -> c.confirmarReserva(confirmacion(reserva, "no-es-uuid")))),
                Arguments.of("liberar sin reserva", llamada(c -> c.liberarReserva(liberacion("")))),
                Arguments.of("liberar con reserva ilegible",
                        llamada(c -> c.liberarReserva(liberacion("no-es-uuid")))));
    }

    /** unArgumentoInvalidoRespondeInvalidArgument verifica el error de cada campo mal formado */
    @ParameterizedTest(name = "{0}")
    @MethodSource("argumentosInvalidos")
    void unArgumentoInvalidoRespondeInvalidArgument(String caso, Llamada llamada) {
        exigirError(() -> llamada.hacer(cliente), Status.Code.INVALID_ARGUMENT, "ARGUMENTO_INVALIDO");
    }

    /** Llamada es una invocación al puerto interno preparada como argumento de una prueba */
    interface Llamada {

        /** hacer ejecuta la invocación con el cliente recibido */
        void hacer(InventarioInternoServiceBlockingStub cliente);
    }

    /** llamada da tipo a una lambda para usarla como argumento */
    private static Llamada llamada(Llamada llamada) {
        return llamada;
    }

    /** confirmar confirma la reserva de la prueba para la orden indicada y devuelve el resultado */
    private static ResultadoConfirmacion confirmar(UUID ordenId) {
        return cliente.confirmarReserva(confirmacion(RESERVA.toString(), ordenId.toString())).getResultado();
    }

    /** liberar libera la reserva de la prueba y devuelve el resultado */
    private static ResultadoLiberacion liberar() {
        return cliente.liberarReserva(liberacion(RESERVA.toString())).getResultado();
    }

    /** consulta arma la petición de una reserva vigente */
    private static ObtenerReservaVigenteRequest consulta(UUID reservaId, String compradorId) {
        return consulta(reservaId.toString(), compradorId);
    }

    /** consulta arma la petición de una reserva vigente con el identificador tal como se recibe */
    private static ObtenerReservaVigenteRequest consulta(String reservaId, String compradorId) {
        return ObtenerReservaVigenteRequest.newBuilder().setReservaId(reservaId).setCompradorId(compradorId).build();
    }

    /** confirmacion arma la petición de confirmar */
    private static ConfirmarReservaRequest confirmacion(String reservaId, String ordenId) {
        return ConfirmarReservaRequest.newBuilder().setReservaId(reservaId).setOrdenId(ordenId).build();
    }

    /** liberacion arma la petición de liberar */
    private static LiberarReservaRequest liberacion(String reservaId) {
        return LiberarReservaRequest.newBuilder().setReservaId(reservaId).build();
    }

    /** exigirError ejecuta una llamada que debe fallar y comprueba su código y su razón */
    private static void exigirError(Runnable llamada, Status.Code codigo, String razon) {
        StatusRuntimeException falla = catchThrowableOfType(StatusRuntimeException.class, llamada::run);

        assertThat(falla.getStatus().getCode()).isEqualTo(codigo);
        assertThat(InventarioConPostgres.razonDe(falla)).isEqualTo(razon);
    }
}
