package ticketera.plataforma.observabilidad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;

/** InterceptorDeMetricasTest comprueba en un servidor en memoria qué se cuenta en cada forma de terminar una llamada */
class InterceptorDeMetricasTest {

    /** NOMBRES_DE_GO es el valor de grpc_code que corresponde a cada código de gRPC */
    private static final Map<Status.Code, String> NOMBRES_DE_GO = Map.ofEntries(
            Map.entry(Status.Code.OK, "OK"),
            Map.entry(Status.Code.CANCELLED, "Canceled"),
            Map.entry(Status.Code.UNKNOWN, "Unknown"),
            Map.entry(Status.Code.INVALID_ARGUMENT, "InvalidArgument"),
            Map.entry(Status.Code.DEADLINE_EXCEEDED, "DeadlineExceeded"),
            Map.entry(Status.Code.NOT_FOUND, "NotFound"),
            Map.entry(Status.Code.ALREADY_EXISTS, "AlreadyExists"),
            Map.entry(Status.Code.PERMISSION_DENIED, "PermissionDenied"),
            Map.entry(Status.Code.RESOURCE_EXHAUSTED, "ResourceExhausted"),
            Map.entry(Status.Code.FAILED_PRECONDITION, "FailedPrecondition"),
            Map.entry(Status.Code.ABORTED, "Aborted"),
            Map.entry(Status.Code.OUT_OF_RANGE, "OutOfRange"),
            Map.entry(Status.Code.UNIMPLEMENTED, "Unimplemented"),
            Map.entry(Status.Code.INTERNAL, "Internal"),
            Map.entry(Status.Code.UNAVAILABLE, "Unavailable"),
            Map.entry(Status.Code.DATA_LOSS, "DataLoss"),
            Map.entry(Status.Code.UNAUTHENTICATED, "Unauthenticated"));

    /** registro guarda las métricas de una sola prueba */
    private final SimpleMeterRegistry registro = new SimpleMeterRegistry();

    /** iniciada se abre cuando una llamada llega al servidor */
    private final CountDownLatch iniciada = new CountDownLatch(1);

    /** enElServicio se abre cuando una llamada ya está dentro del método del servicio */
    private final CountDownLatch enElServicio = new CountDownLatch(1);

    /** libre se abre para que el servicio detenido responda */
    private final CountDownLatch libre = new CountDownLatch(1);

    /** servidor es el servidor en memoria de una sola prueba */
    private Server servidor;

    /** canal es el cliente de ese servidor */
    private ManagedChannel canal;

    /** arrancar levanta un servidor en memoria con el interceptor y un servicio que hace lo que pida el evento */
    @BeforeEach
    void arrancar() throws IOException {
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre)
                .addService(ServerInterceptors.intercept(servicio(), aviso(), new InterceptorDeMetricas(registro)))
                .build()
                .start();
        canal = InProcessChannelBuilder.forName(nombre).build();
    }

    /** detener suelta lo que siga esperando y cierra el canal y el servidor */
    @AfterEach
    void detener() {
        libre.countDown();
        canal.shutdownNow();
        servidor.shutdownNow();
    }

    /** cadaCodigoSeCuentaConElNombreDeGo verifica los diecisiete códigos, una llamada por cada uno */
    @Test
    void cadaCodigoSeCuentaConElNombreDeGo() {
        assertEquals(17, NOMBRES_DE_GO.size());
        assertEquals(Set.of(Status.Code.values()), NOMBRES_DE_GO.keySet());

        Map<String, Double> esperado = new TreeMap<>();
        for (Status.Code codigo : Status.Code.values()) {
            assertEquals(codigo, llamar(codigo.name()));
            esperado.put(NOMBRES_DE_GO.get(codigo), 1.0);
        }

        assertEquals(esperado, contadas());
        assertEquals(17, duraciones());
    }

    /** unaExcepcionNoCapturadaSumaUnaVez verifica que se cuenta el mismo código que recibe el cliente */
    @Test
    void unaExcepcionNoCapturadaSumaUnaVez() {
        assertEquals(Status.Code.UNKNOWN, llamar("EXCEPCION"));

        assertEquals(Map.of("Unknown", 1.0), contadas());
        assertEquals(1, duraciones());
    }

    /** siElServicioRespondeTrasLaCancelacionSeCuentaCanceled verifica que un OK que nadie recibe no cuenta como OK */
    @Test
    void siElServicioRespondeTrasLaCancelacionSeCuentaCanceled() throws Exception {
        try (Context.CancellableContext cancelable = Context.current().withCancellation()) {
            Runnable consulta = () -> pedir("ESPERAR", CallOptions.DEFAULT);
            CompletableFuture<Void> llamada = CompletableFuture.runAsync(cancelable.wrap(consulta));
            assertTrue(enElServicio.await(10, TimeUnit.SECONDS));
            cancelable.cancel(null);
            CompletionException falla = assertThrows(CompletionException.class, llamada::join);
            assertTrue(falla.getMessage().contains("CANCELLED"), falla.getMessage());
        }

        exigirUnaSola("Canceled");
    }

    /** siElPlazoVenceConElServicioOcupadoSeCuentaDeadlineExceeded verifica el plazo vencido antes de responder */
    @Test
    void siElPlazoVenceConElServicioOcupadoSeCuentaDeadlineExceeded() throws Exception {
        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> pedir("ESPERAR", CallOptions.DEFAULT.withDeadlineAfter(500, TimeUnit.MILLISECONDS)));
        assertEquals(Status.Code.DEADLINE_EXCEEDED, falla.getStatus().getCode());

        exigirUnaSola("DeadlineExceeded");
    }

    /** unaCancelacionAntesDeLlegarAlServicioSumaUnaVez verifica la llamada que el servicio nunca llega a cerrar */
    @Test
    void unaCancelacionAntesDeLlegarAlServicioSumaUnaVez() throws Exception {
        ClientCall<ObtenerDisponibilidadRequest, ObtenerDisponibilidadResponse> llamada = abrir(CallOptions.DEFAULT);
        assertTrue(iniciada.await(10, TimeUnit.SECONDS));

        llamada.cancel("el cliente desiste", null);

        exigirUnaSola("Canceled");
    }

    /** unPlazoVencidoAntesDeLlegarAlServicioSumaUnaVez verifica el plazo que vence sin petición completa */
    @Test
    void unPlazoVencidoAntesDeLlegarAlServicioSumaUnaVez() throws Exception {
        abrir(CallOptions.DEFAULT.withDeadlineAfter(500, TimeUnit.MILLISECONDS));

        exigirUnaSola("DeadlineExceeded");
    }

    /** lasEtiquetasSalenDelDescriptorDelMetodo verifica que ningún dato de la petición llega a las etiquetas */
    @Test
    void lasEtiquetasSalenDelDescriptorDelMetodo() {
        llamar("dato-de-la-peticion-1");
        llamar("dato-de-la-peticion-2");

        for (Meter medidor : registro.getMeters()) {
            assertEquals("ticketera.v1.InventarioService", medidor.getId().getTag("grpc_service"));
            assertEquals("ObtenerDisponibilidad", medidor.getId().getTag("grpc_method"));
            for (Tag etiqueta : medidor.getId().getTags()) {
                assertTrue(Set.of("grpc_service", "grpc_method", "grpc_code", "le").contains(etiqueta.getKey()),
                        etiqueta.getKey());
            }
        }
        assertEquals(List.of("grpc.server.handled", "grpc.server.handling"), registro.getMeters().stream()
                .map(medidor -> medidor.getId().getName())
                .filter(nombre -> !nombre.endsWith(".histogram"))
                .sorted()
                .toList());
    }

    /** servicio responde según el evento: un código, una excepción, una espera o una lista vacía */
    private InventarioServiceGrpc.InventarioServiceImplBase servicio() {
        Map<String, Status.Code> codigos = new TreeMap<>();
        for (Status.Code codigo : Status.Code.values()) {
            codigos.put(codigo.name(), codigo);
        }
        return new InventarioServiceGrpc.InventarioServiceImplBase() {
            /** obtenerDisponibilidad termina la llamada como indique el evento pedido */
            @Override
            public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
                    StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
                Status.Code codigo = codigos.getOrDefault(peticion.getEventoId(), Status.Code.OK);
                if ("EXCEPCION".equals(peticion.getEventoId())) {
                    throw new IllegalStateException("falla no capturada");
                }
                if ("ESPERAR".equals(peticion.getEventoId())) {
                    enElServicio.countDown();
                    try {
                        libre.await(1, TimeUnit.SECONDS);
                    } catch (InterruptedException interrumpida) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (codigo != Status.Code.OK) {
                    respuesta.onError(Status.fromCode(codigo).asRuntimeException());
                    return;
                }
                respuesta.onNext(ObtenerDisponibilidadResponse.getDefaultInstance());
                respuesta.onCompleted();
            }
        };
    }

    /** aviso abre la compuerta cuando una llamada ya pasó por el interceptor de métricas */
    private ServerInterceptor aviso() {
        return new ServerInterceptor() {
            /** interceptCall avisa y deja seguir */
            @Override
            public <S, R> ServerCall.Listener<S> interceptCall(
                    ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
                iniciada.countDown();
                return siguiente.startCall(llamada, cabeceras);
            }
        };
    }

    /** llamar pide la disponibilidad del evento y devuelve el código con que terminó */
    private Status.Code llamar(String evento) {
        try {
            pedir(evento, CallOptions.DEFAULT);
            return Status.Code.OK;
        } catch (StatusRuntimeException falla) {
            return falla.getStatus().getCode();
        }
    }

    /** pedir pide la disponibilidad del evento con el plazo de las opciones dadas */
    private void pedir(String evento, CallOptions opciones) {
        InventarioServiceGrpc.newBlockingStub(canal)
                .withDeadline(opciones.getDeadline())
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.newBuilder().setEventoId(evento).build());
    }

    /** abrir inicia una llamada sin enviar la petición */
    private ClientCall<ObtenerDisponibilidadRequest, ObtenerDisponibilidadResponse> abrir(CallOptions opciones) {
        ClientCall<ObtenerDisponibilidadRequest, ObtenerDisponibilidadResponse> llamada =
                canal.newCall(InventarioServiceGrpc.getObtenerDisponibilidadMethod(), opciones);
        llamada.start(new ClientCall.Listener<>() {
        }, new Metadata());
        llamada.request(1);
        return llamada;
    }

    /** exigirUnaSola espera el conteo y comprueba que no llega un segundo */
    private void exigirUnaSola(String codigo) throws InterruptedException {
        esperar(() -> contadas().containsKey(codigo));
        Thread.sleep(1500);

        assertEquals(Map.of(codigo, 1.0), contadas());
        assertEquals(1, duraciones());
    }

    /** contadas devuelve cuántas llamadas se han contado con cada código */
    private Map<String, Double> contadas() {
        Map<String, Double> porCodigo = new TreeMap<>();
        registro.find("grpc.server.handled").counters()
                .forEach(contador -> porCodigo.put(contador.getId().getTag("grpc_code"), contador.count()));
        return porCodigo;
    }

    /** duraciones devuelve cuántas duraciones se han medido */
    private long duraciones() {
        return registro.find("grpc.server.handling").timers().stream().mapToLong(Timer::count).sum();
    }

    /** esperar repite la condición hasta que se cumple o pasan diez segundos */
    private static void esperar(BooleanSupplier condicion) throws InterruptedException {
        long limite = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condicion.getAsBoolean()) {
            assertTrue(System.nanoTime() < limite, "la condición no se cumplió en 10 s");
            Thread.sleep(50);
        }
    }
}
