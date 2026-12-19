package ticketera.ordenes.adaptador.inventario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import io.grpc.Context;
import io.grpc.Deadline;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.Confirmacion;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.ReservaVigente;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.LiberarReservaResponse;
import ticketera.v1.ObtenerReservaVigenteRequest;
import ticketera.v1.ObtenerReservaVigenteResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** ReservasEnInventarioRemotoTest prueba el cliente contra un servidor en proceso con los ejemplos del contrato */
class ReservasEnInventarioRemotoTest {

    /** CARPETA es la de los ejemplos de Inventario, relativa al módulo */
    private static final Path CARPETA = Path.of("../docs/contratos/fixtures/inventario");

    /** RESERVA es el id que usan las pruebas que no parten de un ejemplo */
    private static final UUID RESERVA = UUID.fromString("22222222-2222-4222-8222-222222222222");

    /** ORDEN es el id de orden que usan las pruebas que no parten de un ejemplo */
    private static final UUID ORDEN = UUID.fromString("10000000-0000-4000-8000-000000000001");

    /** PLAZOS son distintos entre sí para saber cuál usó cada llamada */
    private static final ReservasEnInventarioRemoto.Plazos PLAZOS = new ReservasEnInventarioRemoto.Plazos(
            Duration.ofSeconds(30), Duration.ofSeconds(20), Duration.ofSeconds(10));

    private final InventarioFalso inventario = new InventarioFalso();
    private final AtomicReference<String> correlacionRecibida = new AtomicReference<>();
    private final AtomicReference<String> metodoRecibido = new AtomicReference<>();

    private Server servidor;
    private ManagedChannel canal;
    private ReservasEnInventarioRemoto cliente;

    /** arrancar levanta el servidor en proceso, que anota el método y la correlación de cada llamada */
    @BeforeEach
    void arrancar() throws IOException {
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre)
                .addService(ServerInterceptors.intercept(inventario, anotador()))
                .build()
                .start();
        canal = InProcessChannelBuilder.forName(nombre).build();
        cliente = new ReservasEnInventarioRemoto(canal, PLAZOS);
    }

    /** detener cierra el canal y el servidor */
    @AfterEach
    void detener() {
        canal.shutdownNow();
        servidor.shutdownNow();
    }

    /** cadaEjemploTieneSuPrueba falla si cambia la carpeta; los dos de reservar son públicos y no están en el puerto */
    @Test
    void cadaEjemploTieneSuPrueba() throws IOException {
        try (Stream<Path> archivos = Files.list(CARPETA)) {
            assertEquals(List.of("confirmar_ok.json", "confirmar_reserva_vencida.json", "liberar_repetido.json",
                            "obtener_vigente.json", "reservar_asiento_ocupado.json", "reservar_ok.json"),
                    archivos.map(archivo -> archivo.getFileName().toString()).sorted().toList());
        }
    }

    /** obtenerVigenteReproduceElEjemplo compara la petición enviada y la reserva devuelta */
    @Test
    void obtenerVigenteReproduceElEjemplo() throws IOException {
        JsonNode ejemplo = ejemplo("obtener_vigente");
        ObtenerReservaVigenteResponse.Builder esperada = ObtenerReservaVigenteResponse.newBuilder();
        leer(ejemplo, "respuesta", esperada);
        inventario.alObtener = salida -> responder(salida, esperada.build());

        ReservaVigente reserva = conCorrelacion(ejemplo, () -> cliente.obtenerVigente(
                UUID.fromString(texto(ejemplo, "reservaId")), texto(ejemplo, "compradorId")));

        comprobarPeticion(ejemplo, ObtenerReservaVigenteRequest.newBuilder());
        assertEquals(new ReservaVigente(RESERVA, "28034012-fc1d-45dd-b034-1b324758f0dc",
                "b681796d-f802-6bbd-6bd6-e80c50db6ed7", "b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d",
                Instant.parse("2027-01-15T18:10:00Z")), reserva);
    }

    /** confirmarReproduceElEjemplo compara la petición enviada y el resultado de la confirmación */
    @ParameterizedTest
    @CsvSource({"confirmar_ok, CONFIRMADA", "confirmar_reserva_vencida, NO_VIGENTE"})
    void confirmarReproduceElEjemplo(String caso, Confirmacion resultado) throws IOException {
        JsonNode ejemplo = ejemplo(caso);
        ConfirmarReservaResponse.Builder esperada = ConfirmarReservaResponse.newBuilder();
        leer(ejemplo, "respuesta", esperada);
        inventario.alConfirmar = salida -> responder(salida, esperada.build());

        Confirmacion obtenido = conCorrelacion(ejemplo, () -> cliente.confirmar(
                UUID.fromString(texto(ejemplo, "reservaId")), UUID.fromString(texto(ejemplo, "ordenId"))));

        comprobarPeticion(ejemplo, ConfirmarReservaRequest.newBuilder());
        assertEquals(resultado, obtenido);
    }

    /** liberarRepetidoReproduceElEjemplo verifica que una reserva ya libre termina sin error */
    @Test
    void liberarRepetidoReproduceElEjemplo() throws IOException {
        JsonNode ejemplo = ejemplo("liberar_repetido");
        LiberarReservaResponse.Builder esperada = LiberarReservaResponse.newBuilder();
        leer(ejemplo, "respuesta", esperada);
        inventario.alLiberar = salida -> responder(salida, esperada.build());

        conCorrelacion(ejemplo, () -> {
            cliente.liberar(UUID.fromString(texto(ejemplo, "reservaId")));
            return null;
        });

        comprobarPeticion(ejemplo, LiberarReservaRequest.newBuilder());
    }

    /** sinCorrelacionAbiertaNoViajaElHeader verifica que el cliente no inventa un id */
    @Test
    void sinCorrelacionAbiertaNoViajaElHeader() {
        inventario.alLiberar = salida -> responder(salida, LiberarReservaResponse.newBuilder()
                .setResultado(ticketera.v1.ResultadoLiberacion.RESULTADO_LIBERACION_LIBERADA)
                .build());

        cliente.liberar(RESERVA);

        assertNull(correlacionRecibida.get());
    }

    /** unRechazoConfirmadoSeTraduceAlMotivoDeOrdenes verifica cada par de código y razón del contrato */
    @ParameterizedTest
    @CsvSource({
            "INVALID_ARGUMENT, ARGUMENTO_INVALIDO",
            "NOT_FOUND, NO_ENCONTRADO",
            "FAILED_PRECONDITION, RESERVA_NO_VIGENTE",
            "INTERNAL, TRANSICION_INVALIDA"})
    void unRechazoConfirmadoSeTraduceAlMotivoDeOrdenes(com.google.rpc.Code codigo, String razon) {
        inventario.fallarCon(ErroresGrpc.crear(codigo, razon, "detalle del servicio"));

        for (Runnable operacion : operaciones()) {
            ErrorOrdenes error = assertThrows(ErrorOrdenes.class, operacion::run);
            assertEquals(ErrorOrdenes.Motivo.valueOf(razon), error.motivo());
            assertEquals("detalle del servicio", error.getMessage());
        }
    }

    /** sinRespuestaNoEsUnResultado verifica que la falta de respuesta no se confunde con un rechazo */
    @ParameterizedTest
    @CsvSource({"UNAVAILABLE", "DEADLINE_EXCEEDED", "RESOURCE_EXHAUSTED", "CANCELLED"})
    void sinRespuestaNoEsUnResultado(io.grpc.Status.Code codigo) {
        inventario.fallarCon(io.grpc.Status.fromCode(codigo).asRuntimeException());

        for (Runnable operacion : operaciones()) {
            InventarioSinRespuesta falla = assertThrows(InventarioSinRespuesta.class, operacion::run);
            assertEquals(codigo, falla.codigo());
            assertInstanceOf(ResultadoSinConfirmar.class, falla,
                    "el orquestador la reconoce sin depender de este adaptador");
        }
    }

    /** unaFallaInesperadaNoSaleComoErrorGrpc verifica que Órdenes no reenvía al comprador el estado de Inventario */
    @ParameterizedTest
    @CsvSource({
            "INTERNAL, ERROR_INTERNO",
            "NOT_FOUND, OTRA_RAZON",
            "FAILED_PRECONDITION, ASIENTO_NO_DISPONIBLE",
            "PERMISSION_DENIED, PERMISO_DENEGADO"})
    void unaFallaInesperadaNoSaleComoErrorGrpc(com.google.rpc.Code codigo, String razon) {
        inventario.fallarCon(ErroresGrpc.crear(codigo, razon, "detalle"));

        for (Runnable operacion : operaciones()) {
            IllegalStateException falla = assertThrows(IllegalStateException.class, operacion::run);
            assertInstanceOf(StatusRuntimeException.class, falla.getCause());
        }
    }

    /** unCodigoSinDetalleTampocoEsUnRechazo verifica que sin ErrorInfo no se da nada por confirmado */
    @ParameterizedTest
    @CsvSource({"NOT_FOUND", "UNIMPLEMENTED", "UNKNOWN"})
    void unCodigoSinDetalleTampocoEsUnRechazo(io.grpc.Status.Code codigo) {
        inventario.fallarCon(io.grpc.Status.fromCode(codigo).asRuntimeException());

        for (Runnable operacion : operaciones()) {
            assertThrows(IllegalStateException.class, operacion::run);
        }
    }

    /** unaRespuestaSinResultadoNoCuentaComoExito verifica las respuestas vacías de las tres operaciones */
    @Test
    void unaRespuestaSinResultadoNoCuentaComoExito() {
        inventario.alObtener = salida -> responder(salida, ObtenerReservaVigenteResponse.getDefaultInstance());
        inventario.alConfirmar = salida -> responder(salida, ConfirmarReservaResponse.getDefaultInstance());
        inventario.alLiberar = salida -> responder(salida, LiberarReservaResponse.getDefaultInstance());

        for (Runnable operacion : operaciones()) {
            assertThrows(IllegalStateException.class, operacion::run);
        }
    }

    /** cadaOperacionViajaConSuPlazo verifica el plazo que ve el servidor en cada llamada */
    @Test
    void cadaOperacionViajaConSuPlazo() {
        AtomicReference<Duration> restante = new AtomicReference<>();
        inventario.alObtener = salida -> anotarPlazo(restante, salida);
        inventario.alConfirmar = salida -> anotarPlazo(restante, salida);
        inventario.alLiberar = salida -> anotarPlazo(restante, salida);
        List<Duration> esperados = List.of(PLAZOS.obtenerVigente(), PLAZOS.confirmar(), PLAZOS.liberar());

        for (int i = 0; i < esperados.size(); i++) {
            assertThrows(InventarioSinRespuesta.class, operaciones().get(i)::run);
            Duration plazo = esperados.get(i);
            assertTrue(restante.get().compareTo(plazo) <= 0 && restante.get().compareTo(plazo.minusSeconds(5)) > 0,
                    "plazo " + plazo + ", restante " + restante.get());
        }
    }

    /** elPlazoVencidoEsSinRespuesta verifica un servidor que recibe la llamada y nunca contesta */
    @Test
    void elPlazoVencidoEsSinRespuesta() {
        Duration corto = Duration.ofMillis(200);
        cliente = new ReservasEnInventarioRemoto(canal, new ReservasEnInventarioRemoto.Plazos(corto, corto, corto));

        for (Runnable operacion : operaciones()) {
            InventarioSinRespuesta falla = assertThrows(InventarioSinRespuesta.class, operacion::run);
            assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, falla.codigo());
        }
    }

    /** elPlazoDeLaLlamadaDeOrigenTambienCuenta verifica que un plazo exterior más corto corta antes */
    @Test
    void elPlazoDeLaLlamadaDeOrigenTambienCuenta() throws Exception {
        ScheduledExecutorService reloj = Executors.newSingleThreadScheduledExecutor();
        Context.CancellableContext origen =
                Context.current().withDeadline(Deadline.after(200, TimeUnit.MILLISECONDS), reloj);
        try {
            long inicio = System.nanoTime();
            InventarioSinRespuesta falla = assertThrows(InventarioSinRespuesta.class,
                    () -> origen.run(() -> cliente.liberar(RESERVA)));

            assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED, falla.codigo());
            assertTrue(Duration.ofNanos(System.nanoTime() - inicio).compareTo(Duration.ofSeconds(5)) < 0);
        } finally {
            origen.close();
            reloj.shutdownNow();
        }
    }

    /** operaciones devuelve una llamada a cada método del puerto, en orden: obtener, confirmar y liberar */
    private List<Runnable> operaciones() {
        return List.of(
                () -> cliente.obtenerVigente(RESERVA, "comprador-1"),
                () -> cliente.confirmar(RESERVA, ORDEN),
                () -> cliente.liberar(RESERVA));
    }

    /** anotador guarda el método y la correlación con que llega cada llamada */
    private ServerInterceptor anotador() {
        return new ServerInterceptor() {
            /** interceptCall anota los datos y deja seguir la llamada */
            @Override
            public <S, R> ServerCall.Listener<S> interceptCall(
                    ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
                metodoRecibido.set(llamada.getMethodDescriptor().getFullMethodName());
                correlacionRecibida.set(cabeceras.get(
                        Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER)));
                return siguiente.startCall(llamada, cabeceras);
            }
        };
    }

    /** comprobarPeticion compara el método, la correlación y la petición recibida con los del ejemplo */
    private void comprobarPeticion(JsonNode ejemplo, Message.Builder esperada) throws InvalidProtocolBufferException {
        leer(ejemplo, "solicitud", esperada);
        assertEquals(ejemplo.get("metodo").asString(), metodoRecibido.get());
        assertEquals(ejemplo.get("cabeceras").get(Correlacion.CABECERA).asString(), correlacionRecibida.get());
        assertEquals(esperada.build(), inventario.peticion.get());
    }

    /** conCorrelacion hace la llamada dentro del flujo con el id de correlación del ejemplo */
    private static <T> T conCorrelacion(JsonNode ejemplo, java.util.function.Supplier<T> llamada) {
        try (Correlacion.Ambito ambito = Correlacion.abrir(ejemplo.get("cabeceras").get(Correlacion.CABECERA)
                .asString())) {
            return llamada.get();
        }
    }

    /** ejemplo lee el archivo del caso y comprueba que su nombre coincide */
    private static JsonNode ejemplo(String caso) throws IOException {
        JsonNode ejemplo = JsonMapper.builder().build().readTree(Files.readString(CARPETA.resolve(caso + ".json")));
        assertEquals(caso, ejemplo.get("caso").asString());
        return ejemplo;
    }

    /** leer convierte una parte del ejemplo en su mensaje Protobuf */
    private static void leer(JsonNode ejemplo, String parte, Message.Builder destino)
            throws InvalidProtocolBufferException {
        JsonFormat.parser().merge(ejemplo.get(parte).toString(), destino);
    }

    /** texto devuelve un campo de la solicitud del ejemplo */
    private static String texto(JsonNode ejemplo, String campo) {
        return ejemplo.get("solicitud").get(campo).asString();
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

    /** InventarioFalso anota cada petición y hace lo que diga la prueba; si no dice nada, nunca contesta */
    private static final class InventarioFalso extends InventarioInternoServiceGrpc.InventarioInternoServiceImplBase {

        private final AtomicReference<Message> peticion = new AtomicReference<>();
        private volatile Consumer<StreamObserver<ObtenerReservaVigenteResponse>> alObtener = salida -> { };
        private volatile Consumer<StreamObserver<ConfirmarReservaResponse>> alConfirmar = salida -> { };
        private volatile Consumer<StreamObserver<LiberarReservaResponse>> alLiberar = salida -> { };

        /** fallarCon hace que las tres operaciones terminen con el mismo error */
        void fallarCon(StatusRuntimeException error) {
            alObtener = salida -> salida.onError(error);
            alConfirmar = salida -> salida.onError(error);
            alLiberar = salida -> salida.onError(error);
        }

        /** obtenerReservaVigente anota la petición y delega en la prueba */
        @Override
        public void obtenerReservaVigente(ObtenerReservaVigenteRequest entrada,
                StreamObserver<ObtenerReservaVigenteResponse> salida) {
            peticion.set(entrada);
            alObtener.accept(salida);
        }

        /** confirmarReserva anota la petición y delega en la prueba */
        @Override
        public void confirmarReserva(ConfirmarReservaRequest entrada,
                StreamObserver<ConfirmarReservaResponse> salida) {
            peticion.set(entrada);
            alConfirmar.accept(salida);
        }

        /** liberarReserva anota la petición y delega en la prueba */
        @Override
        public void liberarReserva(LiberarReservaRequest entrada, StreamObserver<LiberarReservaResponse> salida) {
            peticion.set(entrada);
            alLiberar.accept(salida);
        }
    }
}
