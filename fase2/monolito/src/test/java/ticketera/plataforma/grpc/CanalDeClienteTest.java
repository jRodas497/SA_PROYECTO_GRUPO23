package ticketera.plataforma.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.Code;
import com.google.rpc.ErrorInfo;
import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerTransportFilter;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.ListarEventosRequest;
import ticketera.v1.ListarEventosResponse;

/** CanalDeClienteTest prueba el canal con un servidor de red en un puerto libre */
class CanalDeClienteTest {

    /** CAIDA es lo que dura apagado el servidor; con 12 s la espera por defecto de gRPC suele pasar el límite */
    private static final Duration CAIDA = Duration.ofSeconds(12);

    /** LIMITE es lo máximo que puede tardar en volver a responder tras el reinicio */
    private static final Duration LIMITE = Duration.ofSeconds(3);

    private final AtomicInteger conexiones = new AtomicInteger();
    private final CountDownLatch recibida = new CountDownLatch(1);
    private final AtomicReference<StreamObserver<ListarEventosResponse>> pendiente = new AtomicReference<>();

    private volatile boolean retener;
    private volatile boolean sinBase;
    private Server servidor;
    private CanalDeCliente canal;

    /** arrancar levanta el servidor en un puerto libre y el canal hacia él */
    @BeforeEach
    void arrancar() throws IOException {
        servidor = servidorEn(0);
        canal = CanalDeCliente.hacia(destino(), "round_robin");
    }

    /** detener cierra el canal y el servidor */
    @AfterEach
    void detener() {
        canal.close();
        servidor.shutdownNow();
    }

    /** llamaPorDnsConRoundRobinYSinTls verifica que el destino dns:/// llega al servidor */
    @Test
    void llamaPorDnsConRoundRobinYSinTls() {
        assertEquals(ListarEventosResponse.getDefaultInstance(), listar());
    }

    /** alCerrarQuedaTerminadoYNoAdmiteLlamadas verifica el estado final del canal */
    @Test
    void alCerrarQuedaTerminadoYNoAdmiteLlamadas() {
        listar();
        assertFalse(canal.cerrado());

        canal.close();

        assertTrue(canal.cerrado());
        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class, this::listar);
        assertEquals(Status.Code.UNAVAILABLE, falla.getStatus().getCode());
    }

    /** elCierreEsperaLaLlamadaEnCurso verifica que una llamada ya enviada recibe su respuesta */
    @Test
    void elCierreEsperaLaLlamadaEnCurso() throws Exception {
        retener = true;
        CompletableFuture<ListarEventosResponse> llamada = CompletableFuture.supplyAsync(this::listar);
        assertTrue(recibida.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> cierre = CompletableFuture.runAsync(canal::close);
        Thread.sleep(200);
        assertFalse(cierre.isDone());
        contestar(pendiente.get());

        assertEquals(ListarEventosResponse.getDefaultInstance(), llamada.get(5, TimeUnit.SECONDS));
        cierre.get(5, TimeUnit.SECONDS);
        assertTrue(canal.cerrado());
    }

    /** elCierreCortaLaLlamadaQueNoTermina verifica que la espera tiene un límite */
    @Test
    void elCierreCortaLaLlamadaQueNoTermina() throws Exception {
        canal.close();
        canal = new CanalDeCliente(Grpc.newChannelBuilder("dns:///127.0.0.1:" + servidor.getPort(),
                io.grpc.InsecureChannelCredentials.create()).build(), Duration.ofMillis(200));
        retener = true;
        CompletableFuture<ListarEventosResponse> llamada = CompletableFuture.supplyAsync(this::listar);
        assertTrue(recibida.await(5, TimeUnit.SECONDS));

        canal.close();

        assertTrue(canal.cerrado());
        ExecutionException falla = assertThrows(ExecutionException.class, () -> llamada.get(5, TimeUnit.SECONDS));
        assertEquals(Status.Code.UNAVAILABLE, Status.fromThrowable(falla.getCause()).getCode());
    }

    /** unaPoliticaDesconocidaSeRechaza verifica que el error aparece al crear el canal */
    @Test
    void unaPoliticaDesconocidaSeRechaza() {
        IllegalArgumentException falla = assertThrows(IllegalArgumentException.class,
                () -> CanalDeCliente.hacia("dns:///127.0.0.1:1", "reparto_magico"));

        assertTrue(falla.getMessage().contains("reparto_magico"));
    }

    /** trasUnReinicioDelServidorVuelveAResponderEnPocosSegundos verifica la reconexión después de una caída */
    @Test
    void trasUnReinicioDelServidorVuelveAResponderEnPocosSegundos() throws Exception {
        listar();
        int puerto = servidor.getPort();
        servidor.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        long finDeLaCaida = System.nanoTime() + CAIDA.toNanos();
        while (System.nanoTime() < finDeLaCaida) {
            assertEquals(Status.Code.UNAVAILABLE, codigoAlListar());
            Thread.sleep(500);
        }

        servidor = servidorEn(puerto);
        long reinicio = System.nanoTime();
        while (codigoAlListar() != Status.Code.OK && System.nanoTime() - reinicio < LIMITE.toNanos()) {
            Thread.sleep(500);
        }

        Duration tardanza = Duration.ofNanos(System.nanoTime() - reinicio);
        assertEquals(Status.Code.OK, codigoAlListar());
        assertTrue(tardanza.compareTo(LIMITE) < 0, "tardó " + tardanza);
    }

    /** unaRafagaDeUnavailablePideUnSoloReinicio verifica el máximo de un pedido por segundo con veinte fallas */
    @Test
    void unaRafagaDeUnavailablePideUnSoloReinicio() throws Exception {
        ContadorDeReinicios contador = conContador("dns:///127.0.0.1:1");

        long inicio = System.nanoTime();
        try (ExecutorService hilos = Executors.newFixedThreadPool(20)) {
            Callable<Status.Code> llamada = this::codigoAlListar;
            for (Future<Status.Code> codigo : hilos.invokeAll(Collections.nCopies(20, llamada))) {
                assertEquals(Status.Code.UNAVAILABLE, codigo.get());
            }
        }

        assertTrue(Duration.ofNanos(System.nanoTime() - inicio).compareTo(Duration.ofSeconds(1)) < 0);
        assertEquals(1, contador.reinicios.get());
        Thread.sleep(1100);
        codigoAlListar();
        assertEquals(2, contador.reinicios.get());
    }

    /** conElServidorSanoElReinicioNoAbreConexiones verifica un UNAVAILABLE que responde el propio servicio */
    @Test
    void conElServidorSanoElReinicioNoAbreConexiones() throws Exception {
        ContadorDeReinicios contador = conContador(destino());
        conexiones.set(0);
        listar();
        sinBase = true;

        for (int i = 0; i < 3; i++) {
            StatusRuntimeException falla = assertThrows(StatusRuntimeException.class, this::listar);
            assertEquals(Status.Code.UNAVAILABLE, falla.getStatus().getCode());
            assertEquals("La base de datos no responde", falla.getStatus().getDescription());
            assertEquals("BASE_NO_DISPONIBLE", razon(falla));
            Thread.sleep(1100);
        }
        sinBase = false;
        listar();

        assertEquals(3, contador.reinicios.get());
        assertEquals(1, conexiones.get(), "conexiones que vio el servidor");
    }

    /** servidorEn levanta un servidor que contesta, retiene la respuesta o dice que no tiene base, según la prueba */
    private Server servidorEn(int puerto) throws IOException {
        return Grpc.newServerBuilderForPort(puerto, InsecureServerCredentials.create())
                .addTransportFilter(new ServerTransportFilter() {
                    /** transportReady cuenta cada conexión que se abre */
                    @Override
                    public Attributes transportReady(Attributes atributos) {
                        conexiones.incrementAndGet();
                        return atributos;
                    }
                })
                .addService(new CatalogoServiceGrpc.CatalogoServiceImplBase() {
                    /** listarEventos responde según el modo de la prueba */
                    @Override
                    public void listarEventos(ListarEventosRequest peticion,
                            StreamObserver<ListarEventosResponse> respuesta) {
                        if (sinBase) {
                            respuesta.onError(ErroresGrpc.crear(
                                    Code.UNAVAILABLE, "BASE_NO_DISPONIBLE", "La base de datos no responde"));
                        } else if (retener) {
                            pendiente.set(respuesta);
                        } else {
                            contestar(respuesta);
                        }
                        recibida.countDown();
                    }
                })
                .build()
                .start();
    }

    /** destino devuelve la dirección dns:/// del servidor de la prueba */
    private String destino() {
        return "dns:///127.0.0.1:" + servidor.getPort();
    }

    /** conContador reemplaza el canal por uno igual que además cuenta los pedidos de reconexión */
    private ContadorDeReinicios conContador(String destino) {
        canal.close();
        ContadorDeReinicios contador = new ContadorDeReinicios(CanalDeCliente.abrir(destino, "round_robin"));
        canal = new CanalDeCliente(contador, Duration.ofSeconds(5));
        return contador;
    }

    /** codigoAlListar hace una llamada y devuelve el código con que termina */
    private Status.Code codigoAlListar() {
        try {
            listar();
            return Status.Code.OK;
        } catch (StatusRuntimeException falla) {
            return falla.getStatus().getCode();
        }
    }

    /** razon devuelve el reason del ErrorInfo de un error */
    private static String razon(StatusRuntimeException falla) throws InvalidProtocolBufferException {
        return StatusProto.fromThrowable(falla).getDetails(0).unpack(ErrorInfo.class).getReason();
    }

    /** listar hace una llamada con plazo por el canal */
    private ListarEventosResponse listar() {
        return CatalogoServiceGrpc.newBlockingStub(canal.canal())
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .listarEventos(ListarEventosRequest.getDefaultInstance());
    }

    /** contestar envía una respuesta vacía y termina la llamada */
    private static void contestar(StreamObserver<ListarEventosResponse> respuesta) {
        respuesta.onNext(ListarEventosResponse.getDefaultInstance());
        respuesta.onCompleted();
    }

    /** ContadorDeReinicios delega en un canal real y cuenta los pedidos de reconexión */
    private static final class ContadorDeReinicios extends ManagedChannel {

        private final ManagedChannel real;
        private final AtomicInteger reinicios = new AtomicInteger();

        /** ContadorDeReinicios recibe el canal real */
        ContadorDeReinicios(ManagedChannel real) {
            this.real = real;
        }

        /** resetConnectBackoff cuenta el pedido y lo pasa al canal real */
        @Override
        public void resetConnectBackoff() {
            reinicios.incrementAndGet();
            real.resetConnectBackoff();
        }

        /** newCall delega en el canal real */
        @Override
        public <S, R> ClientCall<S, R> newCall(MethodDescriptor<S, R> metodo, CallOptions opciones) {
            return real.newCall(metodo, opciones);
        }

        /** authority delega en el canal real */
        @Override
        public String authority() {
            return real.authority();
        }

        /** shutdown delega en el canal real */
        @Override
        public ManagedChannel shutdown() {
            real.shutdown();
            return this;
        }

        /** shutdownNow delega en el canal real */
        @Override
        public ManagedChannel shutdownNow() {
            real.shutdownNow();
            return this;
        }

        /** isShutdown delega en el canal real */
        @Override
        public boolean isShutdown() {
            return real.isShutdown();
        }

        /** isTerminated delega en el canal real */
        @Override
        public boolean isTerminated() {
            return real.isTerminated();
        }

        /** awaitTermination delega en el canal real */
        @Override
        public boolean awaitTermination(long espera, TimeUnit unidad) throws InterruptedException {
            return real.awaitTermination(espera, unidad);
        }
    }
}
