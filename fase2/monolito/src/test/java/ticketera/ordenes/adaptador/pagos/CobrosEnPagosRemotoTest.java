package ticketera.ordenes.adaptador.pagos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.seguridad.RegistroCapturado;
import ticketera.v1.CobrarOrdenRequest;
import ticketera.v1.CobrarOrdenResponse;
import ticketera.v1.ConsultarPagoRequest;
import ticketera.v1.ConsultarPagoResponse;
import ticketera.v1.EstadoPago;
import ticketera.v1.Pago;
import ticketera.v1.PagosServiceGrpc;
import ticketera.v1.ResultadoReversion;
import ticketera.v1.RevertirPagoRequest;
import ticketera.v1.RevertirPagoResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** CobrosEnPagosRemotoTest prueba el cliente contra un servidor de Pagos en proceso, que no es el servicio real */
class CobrosEnPagosRemotoTest {

    /** CARPETA es la de las secuencias de la Saga, relativa al módulo */
    private static final Path CARPETA = Path.of("../docs/contratos/fixtures/saga");

    /** PLAZOS son distintos entre sí para saber cuál usó cada llamada */
    private static final CobrosEnPagosRemoto.Plazos PLAZOS = new CobrosEnPagosRemoto.Plazos(
            Duration.ofSeconds(30), Duration.ofSeconds(20), Duration.ofSeconds(10));

    private static final String COBRAR = "ticketera.v1.PagosService/CobrarOrden";
    private static final String CONSULTAR = "ticketera.v1.PagosService/ConsultarPago";
    private static final String REVERTIR = "ticketera.v1.PagosService/RevertirPago";

    private final PagosFalso pagos = new PagosFalso();
    private final List<String> llamadas = Collections.synchronizedList(new ArrayList<>());
    private final List<String> correlaciones = Collections.synchronizedList(new ArrayList<>());
    private final List<String> desvios = Collections.synchronizedList(new ArrayList<>());

    private Server servidor;
    private ManagedChannel canal;
    private CobrosEnPagosRemoto cliente;

    /** arrancar levanta el servidor en proceso, que anota el método y la correlación de cada llamada */
    @BeforeEach
    void arrancar() throws IOException {
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre)
                .addService(ServerInterceptors.intercept(pagos, anotador()))
                .build()
                .start();
        canal = InProcessChannelBuilder.forName(nombre).build();
        cliente = new CobrosEnPagosRemoto(canal, PLAZOS);
    }

    /** detener cierra el canal y el servidor */
    @AfterEach
    void detener() {
        canal.shutdownNow();
        servidor.shutdownNow();
    }

    /** timeoutConElPagoYaAprobadoNoVuelveACobrar reproduce timeout_con_cobro.json: la consulta encuentra el pago */
    @Test
    void timeoutConElPagoYaAprobadoNoVuelveACobrar() throws IOException {
        JsonNode caso = caso("timeout_con_cobro");
        pagos.reproducir(pasosDePagos(caso));

        conCorrelacion(caso, () -> cliente.cobrar(ordenDe(caso)));

        assertEquals(List.of(COBRAR, CONSULTAR), llamadas);
        assertEquals(List.of(), desvios);
        assertEquals(List.of("fixture-timeout-con-cobro", "fixture-timeout-con-cobro"), correlaciones);
    }

    /** timeoutSinPagoRepiteElCobroEnLaPasadaSiguiente reproduce timeout_sin_cobro.json en dos pasadas */
    @Test
    void timeoutSinPagoRepiteElCobroEnLaPasadaSiguiente() throws IOException {
        JsonNode caso = caso("timeout_sin_cobro");
        pagos.reproducir(pasosDePagos(caso));
        Orden orden = ordenDe(caso);

        PagosSinRespuesta falla = assertThrows(PagosSinRespuesta.class,
                () -> conCorrelacion(caso, () -> cliente.cobrar(orden)));

        assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, falla.codigo());
        assertEquals(List.of(COBRAR, CONSULTAR), llamadas);

        conCorrelacion(caso, () -> cliente.cobrar(orden));

        assertEquals(List.of(COBRAR, CONSULTAR, COBRAR), llamadas);
        assertEquals(List.of(), desvios);
    }

    /** unCobroQueResponde verifica que una respuesta a tiempo no consulta nada */
    @Test
    void unCobroQueRespondeNoConsulta() {
        pagos.alCobrar = (entrada, salida) -> responder(salida,
                CobrarOrdenResponse.newBuilder().setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).setCreado(true)
                        .build());

        cliente.cobrar(orden());

        assertEquals(List.of(COBRAR), llamadas);
    }

    /** siLaConsultaTampocoRespondeNoSeDaNadaPorHecho verifica que sin la consulta no se decide nada */
    @ParameterizedTest
    @CsvSource({"UNAVAILABLE", "DEADLINE_EXCEEDED", "INTERNAL", "RESOURCE_EXHAUSTED"})
    void siLaConsultaTampocoRespondeNoSeDaNadaPorHecho(io.grpc.Status.Code codigoDeLaConsulta) {
        pagos.alCobrar = (entrada, salida) -> salida.onError(
                io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(
                io.grpc.Status.fromCode(codigoDeLaConsulta).asRuntimeException());

        PagosSinRespuesta falla = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

        assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, falla.codigo());
        assertEquals(List.of(COBRAR, CONSULTAR), llamadas);
    }

    /** unTimeoutNuncaRechazaLaOrden verifica que sin respuesta el adaptador solo da por hecho lo que Pagos confirma */
    @ParameterizedTest
    @CsvSource({"UNAVAILABLE", "DEADLINE_EXCEEDED", "CANCELLED", "INTERNAL", "UNKNOWN"})
    void unTimeoutNuncaRechazaLaOrden(io.grpc.Status.Code codigo) {
        pagos.alCobrar = (entrada, salida) -> salida.onError(io.grpc.Status.fromCode(codigo).asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> salida.onError(
                ErroresGrpc.crear(com.google.rpc.Code.NOT_FOUND, "PAGO_NO_ENCONTRADO", "sin pago"));

        PagosSinRespuesta sinPago = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        assertInstanceOf(ResultadoSinConfirmar.class, sinPago);
        assertEquals(codigo, sinPago.codigo());

        pagos.alConsultar = (entrada, salida) -> responder(salida,
                ConsultarPagoResponse.newBuilder().setPago(pago(EstadoPago.ESTADO_PAGO_RECHAZADO)).build());
        cliente.cobrar(orden());
    }

    /** saturadoNoConsulta verifica que un rechazo antes de tocar la base no se confirma con una consulta */
    @Test
    void saturadoNoConsulta() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(
                ErroresGrpc.crear(com.google.rpc.Code.RESOURCE_EXHAUSTED, "PAGOS_SATURADO", "saturado"));

        PagosSinRespuesta falla = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));

        assertEquals(io.grpc.Status.Code.RESOURCE_EXHAUSTED, falla.codigo());
        assertEquals(List.of(COBRAR), llamadas);
    }

    /** cobroDistintoNoSeReintenta verifica que se registra un ERROR y se da por pedido, sin consultar */
    @Test
    void cobroDistintoNoSeReintenta() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(
                ErroresGrpc.crear(com.google.rpc.Code.FAILED_PRECONDITION, "COBRO_DISTINTO", "otro monto"));

        try (RegistroCapturado registro = new RegistroCapturado(CobrosEnPagosRemoto.class.getName())) {
            cliente.cobrar(orden());

            assertEquals(1, registro.eventos(Level.ERROR).size());
        }
        assertEquals(List.of(COBRAR), llamadas);
    }

    /** unaFallaInesperadaNoSeDaPorSinRespuesta verifica que un error del contrato distinto no se reintenta */
    @ParameterizedTest
    @CsvSource({
            "INVALID_ARGUMENT, ARGUMENTO_INVALIDO",
            "FAILED_PRECONDITION, OTRA_RAZON",
            "NOT_FOUND, PAGO_NO_ENCONTRADO",
            "UNAUTHENTICATED, TOKEN_INVALIDO"})
    void unaFallaInesperadaNoSeDaPorSinRespuesta(com.google.rpc.Code codigo, String razon) {
        pagos.alCobrar = (entrada, salida) -> salida.onError(ErroresGrpc.crear(codigo, razon, "detalle"));
        pagos.alRevertir = (entrada, salida) -> salida.onError(ErroresGrpc.crear(codigo, razon, "detalle"));

        assertThrows(IllegalStateException.class, () -> cliente.cobrar(orden()));
        assertThrows(IllegalStateException.class, () -> cliente.revertir(UUID.randomUUID()));

        assertEquals(List.of(COBRAR, REVERTIR), llamadas, "ninguna consulta");
    }

    /** revertirTerminaConElPagoRevertido verifica la respuesta que deja seguir con la liberación */
    @Test
    void revertirTerminaConElPagoRevertido() {
        pagos.alRevertir = (entrada, salida) -> responder(salida, RevertirPagoResponse.newBuilder()
                .setResultado(ResultadoReversion.RESULTADO_REVERSION_REVERTIDO)
                .setPago(pago(EstadoPago.ESTADO_PAGO_REVERTIDO))
                .build());

        cliente.revertir(UUID.randomUUID());

        assertEquals(List.of(REVERTIR), llamadas);
    }

    /** sinPagoAprobadoAlRevertirSeRegistraUnaVezPorOrden verifica ReversionSinPago y un solo ERROR por orden */
    @Test
    void sinPagoAprobadoAlRevertirSeRegistraUnaVezPorOrden() {
        pagos.alRevertir = (entrada, salida) -> responder(salida, RevertirPagoResponse.newBuilder()
                .setResultado(ResultadoReversion.RESULTADO_REVERSION_SIN_PAGO_APROBADO).build());
        UUID una = UUID.randomUUID();
        UUID otra = UUID.randomUUID();

        try (RegistroCapturado registro = new RegistroCapturado(CobrosEnPagosRemoto.class.getName())) {
            ReversionSinPago primera = assertThrows(ReversionSinPago.class, () -> cliente.revertir(una));
            assertThrows(ReversionSinPago.class, () -> cliente.revertir(una));
            assertEquals(1, registro.eventos(Level.ERROR).size(), "la misma orden no se registra otra vez");

            assertThrows(ReversionSinPago.class, () -> cliente.revertir(otra));
            assertEquals(2, registro.eventos(Level.ERROR).size(), "otra orden sí se registra");
            assertEquals(una, primera.ordenId());
            assertInstanceOf(ResultadoSinConfirmar.class, primera);
        }
    }

    /** reversionSinRespuestaYaAplicadaSigueSinRepetir verifica la consulta que dice REVERTIDO */
    @Test
    void reversionSinRespuestaYaAplicadaSigueSinRepetir() {
        pagos.alRevertir = (entrada, salida) -> salida.onError(io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> responder(salida,
                ConsultarPagoResponse.newBuilder().setPago(pago(EstadoPago.ESTADO_PAGO_REVERTIDO)).build());

        cliente.revertir(UUID.randomUUID());

        assertEquals(List.of(REVERTIR, CONSULTAR), llamadas);
    }

    /** reversionSinRespuestaConOtroEstadoOSinConsultaQuedaPendiente verifica que la compensación se repite */
    @Test
    void reversionSinRespuestaConOtroEstadoOSinConsultaQuedaPendiente() {
        pagos.alRevertir = (entrada, salida) -> salida.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> responder(salida,
                ConsultarPagoResponse.newBuilder().setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).build());
        PagosSinRespuesta conOtroEstado = assertThrows(PagosSinRespuesta.class,
                () -> cliente.revertir(UUID.randomUUID()));
        assertEquals(io.grpc.Status.Code.UNAVAILABLE, conOtroEstado.codigo());

        pagos.alConsultar = (entrada, salida) -> salida.onError(
                ErroresGrpc.crear(com.google.rpc.Code.NOT_FOUND, "PAGO_NO_ENCONTRADO", "sin pago"));
        assertThrows(PagosSinRespuesta.class, () -> cliente.revertir(UUID.randomUUID()));

        pagos.alConsultar = (entrada, salida) -> salida.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
        assertThrows(PagosSinRespuesta.class, () -> cliente.revertir(UUID.randomUUID()));
    }

    /** reversionSaturadaNoConsulta verifica el rechazo antes de tocar la base al revertir */
    @Test
    void reversionSaturadaNoConsulta() {
        pagos.alRevertir = (entrada, salida) -> salida.onError(
                ErroresGrpc.crear(com.google.rpc.Code.RESOURCE_EXHAUSTED, "PAGOS_SATURADO", "saturado"));

        assertThrows(PagosSinRespuesta.class, () -> cliente.revertir(UUID.randomUUID()));

        assertEquals(List.of(REVERTIR), llamadas);
    }

    /** unaRespuestaSinResultadoNoCuentaComoExito verifica que revertir sin resultado conocido es una falla */
    @Test
    void unaRespuestaSinResultadoNoCuentaComoExito() {
        pagos.alRevertir = (entrada, salida) -> responder(salida, RevertirPagoResponse.getDefaultInstance());

        assertThrows(IllegalStateException.class, () -> cliente.revertir(UUID.randomUUID()));
    }

    /** cadaOperacionViajaConSuPlazo verifica el plazo que ve el servidor en el cobro, la reversión y la consulta */
    @Test
    void cadaOperacionViajaConSuPlazo() {
        AtomicReference<Duration> alCobrar = new AtomicReference<>();
        AtomicReference<Duration> alRevertir = new AtomicReference<>();
        AtomicReference<Duration> alConsultar = new AtomicReference<>();
        pagos.alCobrar = (entrada, salida) -> anotarPlazo(alCobrar, salida);
        pagos.alRevertir = (entrada, salida) -> anotarPlazo(alRevertir, salida);
        pagos.alConsultar = (entrada, salida) -> anotarPlazo(alConsultar, salida);

        assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        assertThrows(PagosSinRespuesta.class, () -> cliente.revertir(UUID.randomUUID()));

        assertPlazo(PLAZOS.cobrar(), alCobrar.get());
        assertPlazo(PLAZOS.revertir(), alRevertir.get());
        assertPlazo(PLAZOS.consultar(), alConsultar.get());
    }

    /** elPlazoVencidoEsSinRespuesta verifica un servidor que recibe la llamada y nunca contesta */
    @Test
    void elPlazoVencidoEsSinRespuesta() {
        Duration corto = Duration.ofMillis(200);
        cliente = new CobrosEnPagosRemoto(canal, new CobrosEnPagosRemoto.Plazos(corto, corto, corto));

        PagosSinRespuesta alCobrar = assertThrows(PagosSinRespuesta.class, () -> cliente.cobrar(orden()));
        PagosSinRespuesta alRevertir = assertThrows(PagosSinRespuesta.class,
                () -> cliente.revertir(UUID.randomUUID()));

        assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, alCobrar.codigo());
        assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, alRevertir.codigo());
    }

    /** laCorrelacionViajaEnCadaLlamadaYSinEllaNoSeInventa verifica el header de correlación del cliente */
    @Test
    void laCorrelacionViajaEnCadaLlamadaYSinEllaNoSeInventa() {
        pagos.alCobrar = (entrada, salida) -> salida.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
        pagos.alConsultar = (entrada, salida) -> responder(salida,
                ConsultarPagoResponse.newBuilder().setPago(pago(EstadoPago.ESTADO_PAGO_APROBADO)).build());

        try (Correlacion.Ambito ambito = Correlacion.abrir("compra-123")) {
            cliente.cobrar(orden());
        }
        assertEquals(List.of("compra-123", "compra-123"), correlaciones);

        correlaciones.clear();
        cliente.cobrar(orden());
        assertEquals(java.util.Arrays.asList(null, null), correlaciones);
        assertNull(correlaciones.getFirst());
    }

    /** losPlazosTienenQueSerPositivos verifica la validación de los plazos */
    @Test
    void losPlazosTienenQueSerPositivos() {
        assertThrows(IllegalArgumentException.class, () -> new CobrosEnPagosRemoto.Plazos(
                Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new CobrosEnPagosRemoto.Plazos(
                Duration.ofSeconds(1), Duration.ofSeconds(-1), Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new CobrosEnPagosRemoto.Plazos(
                Duration.ofSeconds(1), Duration.ofSeconds(1), null));
    }

    /** assertPlazo comprueba que lo que le quedaba a la llamada es el plazo, con unos segundos de margen */
    private static void assertPlazo(Duration plazo, Duration restante) {
        assertTrue(restante != null && restante.compareTo(plazo) <= 0 && restante.compareTo(plazo.minusSeconds(5)) > 0,
                "plazo " + plazo + ", restante " + restante);
    }

    /** orden arma una orden de prueba con un monto cualquiera */
    private static Orden orden() {
        return Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1",
                new Dinero("GTQ", 80_000), Instant.parse("2027-01-15T18:10:00Z"),
                Instant.parse("2027-01-15T18:00:00Z"));
    }

    /** ordenDe arma la orden con los datos de la primera solicitud de cobro del ejemplo */
    private static Orden ordenDe(JsonNode caso) {
        JsonNode cobro = pasosDePagos(caso).stream().filter(p -> p.get("metodo").asString().equals(COBRAR))
                .findFirst().orElseThrow().get("solicitud");
        return Orden.nueva(UUID.fromString(cobro.get("ordenId").asString()),
                UUID.fromString(cobro.get("reservaId").asString()), "55555555-5555-4555-8555-555555555555", "clave-1",
                "28034012-fc1d-45dd-b034-1b324758f0dc", "asiento-1",
                new Dinero(cobro.get("monto").get("moneda").asString(),
                        Long.parseLong(cobro.get("monto").get("centavos").asString())),
                Instant.parse("2027-01-15T18:10:00Z"), Instant.parse("2027-01-15T18:00:00Z"));
    }

    /** pago arma el pago de una orden en el estado indicado */
    private static Pago pago(EstadoPago estado) {
        return Pago.newBuilder().setPagoId(UUID.randomUUID().toString()).setEstado(estado).build();
    }

    /** caso lee la secuencia del ejemplo y comprueba que su nombre coincide */
    private static JsonNode caso(String nombre) throws IOException {
        JsonNode caso = JsonMapper.builder().build().readTree(Files.readString(CARPETA.resolve(nombre + ".json")));
        assertEquals(nombre, caso.get("caso").asString());
        return caso;
    }

    /** pasosDePagos devuelve las llamadas a PagosService del ejemplo, en el orden en que empiezan */
    private static List<JsonNode> pasosDePagos(JsonNode caso) {
        List<JsonNode> pasos = new ArrayList<>();
        for (JsonNode paso : caso.get("pasos")) {
            if (paso.has("metodo") && paso.get("metodo").asString().startsWith("ticketera.v1.PagosService/")) {
                pasos.add(paso);
            }
        }
        return pasos;
    }

    /** conCorrelacion ejecuta el trabajo con el id de correlación del ejemplo */
    private static void conCorrelacion(JsonNode caso, Runnable trabajo) {
        String id = pasosDePagos(caso).getFirst().get("cabeceras").get(Correlacion.CABECERA).asString();
        try (Correlacion.Ambito ambito = Correlacion.abrir(id)) {
            trabajo.run();
        }
    }

    /** responder envía una respuesta y termina la llamada */
    private static <T> void responder(StreamObserver<T> salida, T respuesta) {
        salida.onNext(respuesta);
        salida.onCompleted();
    }

    /** anotarPlazo guarda lo que le queda a la llamada y la termina sin resultado */
    private static void anotarPlazo(AtomicReference<Duration> restante, StreamObserver<?> salida) {
        restante.set(Duration.ofNanos(Context.current().getDeadline().timeRemaining(TimeUnit.NANOSECONDS)));
        salida.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
    }

    /** anotador guarda el método y la correlación con que llega cada llamada */
    private ServerInterceptor anotador() {
        return new ServerInterceptor() {
            /** interceptCall anota los datos y deja seguir la llamada */
            @Override
            public <S, R> ServerCall.Listener<S> interceptCall(
                    ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
                llamadas.add(llamada.getMethodDescriptor().getFullMethodName());
                correlaciones.add(cabeceras.get(
                        Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER)));
                return siguiente.startCall(llamada, cabeceras);
            }
        };
    }

    /** PagosFalso hace lo que diga la prueba; si no dice nada, nunca contesta */
    private final class PagosFalso extends PagosServiceGrpc.PagosServiceImplBase {

        private volatile BiConsumer<CobrarOrdenRequest, StreamObserver<CobrarOrdenResponse>> alCobrar =
                (entrada, salida) -> { };
        private volatile BiConsumer<ConsultarPagoRequest, StreamObserver<ConsultarPagoResponse>> alConsultar =
                (entrada, salida) -> { };
        private volatile BiConsumer<RevertirPagoRequest, StreamObserver<RevertirPagoResponse>> alRevertir =
                (entrada, salida) -> { };

        /** reproducir responde cada llamada con el siguiente paso del ejemplo y anota lo que no coincide */
        void reproducir(List<JsonNode> pasos) {
            LinkedList<JsonNode> pendientes = new LinkedList<>(pasos);
            alCobrar = (entrada, salida) -> reproducirPaso(pendientes, COBRAR, entrada, CobrarOrdenRequest.newBuilder(),
                    CobrarOrdenResponse.newBuilder(), salida);
            alConsultar = (entrada, salida) -> reproducirPaso(pendientes, CONSULTAR, entrada,
                    ConsultarPagoRequest.newBuilder(), ConsultarPagoResponse.newBuilder(), salida);
            alRevertir = (entrada, salida) -> reproducirPaso(pendientes, REVERTIR, entrada,
                    RevertirPagoRequest.newBuilder(), RevertirPagoResponse.newBuilder(), salida);
        }

        /** reproducirPaso compara la llamada con el paso siguiente del ejemplo y responde lo que dice */
        private <Q extends Message, R extends Message> void reproducirPaso(LinkedList<JsonNode> pendientes,
                String metodo, Q entrada, Message.Builder esperada, Message.Builder respuesta,
                StreamObserver<R> salida) {
            JsonNode paso = pendientes.poll();
            if (paso == null || !paso.get("metodo").asString().equals(metodo)) {
                desvios.add("llegó " + metodo + " y el ejemplo esperaba "
                        + (paso == null ? "nada" : paso.get("metodo")));
                salida.onError(io.grpc.Status.INTERNAL.asRuntimeException());
                return;
            }
            try {
                JsonFormat.parser().merge(paso.get("solicitud").toString(), esperada);
                if (!esperada.build().equals(entrada)) {
                    desvios.add("la petición de " + metodo + " no es la del ejemplo");
                }
                if (paso.has("error")) {
                    salida.onError(errorDe(paso.get("error")));
                    return;
                }
                JsonFormat.parser().merge(paso.get("respuesta").toString(), respuesta);
                @SuppressWarnings("unchecked")
                R mensaje = (R) respuesta.build();
                responder(salida, mensaje);
            } catch (InvalidProtocolBufferException ilegible) {
                desvios.add("el ejemplo de " + metodo + " no se puede leer: " + ilegible.getMessage());
                salida.onError(io.grpc.Status.INTERNAL.asRuntimeException());
            }
        }

        /** errorDe arma el error gRPC del ejemplo, con su razón si la trae */
        private StatusRuntimeException errorDe(JsonNode error) {
            String codigo = error.get("codigo").asString();
            if (error.has("reason")) {
                return ErroresGrpc.crear(com.google.rpc.Code.valueOf(codigo), error.get("reason").asString(),
                        "ejemplo");
            }
            return io.grpc.Status.fromCode(io.grpc.Status.Code.valueOf(codigo)).asRuntimeException();
        }

        @Override
        public void cobrarOrden(CobrarOrdenRequest entrada, StreamObserver<CobrarOrdenResponse> salida) {
            alCobrar.accept(entrada, salida);
        }

        @Override
        public void consultarPago(ConsultarPagoRequest entrada, StreamObserver<ConsultarPagoResponse> salida) {
            alConsultar.accept(entrada, salida);
        }

        @Override
        public void revertirPago(RevertirPagoRequest entrada, StreamObserver<RevertirPagoResponse> salida) {
            alRevertir.accept(entrada, salida);
        }
    }
}
