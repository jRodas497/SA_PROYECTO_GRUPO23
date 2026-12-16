package ticketera.plataforma.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ListenableFuture;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.LiberarReservaResponse;

/** ServidorInternoTest comprueba la apertura del puerto y el apagado con una llamada en curso */
class ServidorInternoTest {

    private final CountDownLatch llego = new CountDownLatch(1);
    private final CountDownLatch terminar = new CountDownLatch(1);
    private ServidorInterno servidor;
    private ManagedChannel canal;

    /** detener libera la llamada retenida y cierra el canal y el servidor */
    @AfterEach
    void detener() {
        terminar.countDown();
        if (canal != null) {
            canal.shutdownNow();
        }
        if (servidor != null) {
            servidor.stop();
        }
    }

    /** unPuertoOcupadoImpideArrancar verifica que la falla se propaga con el número de puerto */
    @Test
    void unPuertoOcupadoImpideArrancar() throws IOException {
        try (ServerSocket ocupado = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ServidorInterno otro = servidor(ocupado.getLocalPort(), Duration.ofSeconds(1));

            assertThatThrownBy(otro::start)
                    .isInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining(String.valueOf(ocupado.getLocalPort()));
            assertThat(otro.isRunning()).isFalse();
        }
    }

    /** elApagadoEsperaLaLlamadaEnCurso verifica que una llamada que termina a tiempo recibe su respuesta */
    @Test
    void elApagadoEsperaLaLlamadaEnCurso() throws Exception {
        ListenableFuture<LiberarReservaResponse> pendiente = llamadaEnCurso(Duration.ofSeconds(10));
        Thread apagado = Thread.ofVirtual().start(servidor::stop);

        assertThat(apagado.join(Duration.ofMillis(500))).isFalse();
        terminar.countDown();

        assertThat(pendiente.get(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(apagado.join(Duration.ofSeconds(5))).isTrue();
        assertThat(servidor.isRunning()).isFalse();
    }

    /** elApagadoCortaLoQueSuperaLaEspera verifica que una llamada colgada no retiene el apagado */
    @Test
    void elApagadoCortaLoQueSuperaLaEspera() throws Exception {
        ListenableFuture<LiberarReservaResponse> pendiente = llamadaEnCurso(Duration.ofMillis(300));
        Thread apagado = Thread.ofVirtual().start(servidor::stop);

        assertThat(apagado.join(Duration.ofSeconds(5))).isTrue();
        assertThatThrownBy(() -> pendiente.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
    }

    /** llamadaEnCurso arranca el servidor y deja una llamada retenida dentro del servicio */
    private ListenableFuture<LiberarReservaResponse> llamadaEnCurso(Duration espera) throws InterruptedException {
        servidor = servidor(0, espera);
        servidor.start();
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1", servidor.puerto(), InsecureChannelCredentials.create())
                .build();
        ListenableFuture<LiberarReservaResponse> pendiente = InventarioInternoServiceGrpc.newFutureStub(canal)
                .liberarReserva(LiberarReservaRequest.getDefaultInstance());
        assertThat(llego.await(5, TimeUnit.SECONDS)).isTrue();
        return pendiente;
    }

    /** servidor crea un servidor interno cuyo servicio no responde hasta que la prueba lo permite */
    private ServidorInterno servidor(int puerto, Duration espera) {
        InventarioInternoServiceGrpc.InventarioInternoServiceImplBase lento =
                new InventarioInternoServiceGrpc.InventarioInternoServiceImplBase() {
                    /** liberarReserva retiene la llamada hasta que la prueba la suelta */
                    @Override
                    public void liberarReserva(LiberarReservaRequest peticion,
                            StreamObserver<LiberarReservaResponse> respuesta) {
                        llego.countDown();
                        try {
                            terminar.await();
                        } catch (InterruptedException interrumpida) {
                            Thread.currentThread().interrupt();
                        }
                        respuesta.onNext(LiberarReservaResponse.getDefaultInstance());
                        respuesta.onCompleted();
                    }
                };
        return new ServidorInterno(new InetSocketAddress(InetAddress.getLoopbackAddress(), puerto),
                lento.bindService(), espera);
    }
}
