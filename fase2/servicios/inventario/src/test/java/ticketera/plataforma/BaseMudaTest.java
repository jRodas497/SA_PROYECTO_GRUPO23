package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.PropiedadesDeSeguridad;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ReservarAsientoRequest;

/** BaseMudaTest arranca el servicio contra un puerto que acepta la conexión TCP y nunca contesta */
class BaseMudaTest {

    /** ESPERA_MAXIMA es lo que puede tardar la respuesta, por encima del límite de inicio de sesión configurado */
    private static final Duration ESPERA_MAXIMA = Duration.ofSeconds(10);

    /** PLAZO corta la llamada si el servicio se queda esperando a la base */
    private static final Duration PLAZO = Duration.ofSeconds(20);

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    /** baseMuda recibe las conexiones en la cola del sistema y no lee ni escribe en ellas */
    private static ServerSocket baseMuda;

    /** emisor publica el JWKS local con el que se validan los tokens de la prueba */
    private static EmisorDePrueba emisor;

    /** contexto es la aplicación completa con su configuración real de conexión */
    private static ConfigurableApplicationContext contexto;

    /** canal es el cliente del puerto público */
    private static ManagedChannel canal;

    /** arrancar levanta la aplicación apuntada a la base muda, sin salud, expiración ni publicador que compitan por el pool */
    @BeforeAll
    static void arrancar() throws IOException {
        baseMuda = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        emisor = new EmisorDePrueba(LLAVE);
        PropiedadesDeSeguridad seguridad = emisor.propiedades();
        contexto = new SpringApplicationBuilder(Aplicacion.class).run(
                "--spring.grpc.server.address=127.0.0.1",
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--spring.grpc.server.health.schedule.delay=600",
                "--ticketera.inventario.expiracion.intervalo=PT10M",
                "--ticketera.eventos.intervalo=10m",
                "--POSTGRES_HOST=" + baseMuda.getInetAddress().getHostAddress(),
                "--POSTGRES_PUERTO=" + baseMuda.getLocalPort(),
                "--POSTGRES_USUARIO=valor",
                "--POSTGRES_CONTRASENA=valor",
                "--POSTGRES_BASE=valor",
                "--ticketera.seguridad.emisor=" + seguridad.emisor(),
                "--ticketera.seguridad.jwks-uri=" + seguridad.jwksUri(),
                "--ticketera.seguridad.audiencia=" + seguridad.audiencia(),
                "--ticketera.seguridad.jwks-tiempo-limite=2s");
        int puerto = contexto.getBean(GrpcServerLifecycle.class).getPort();
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
    }

    /** detener cierra primero la base muda, para soltar lo que siga esperando, y después el resto */
    @AfterAll
    static void detener() throws IOException {
        baseMuda.close();
        canal.shutdownNow();
        contexto.close();
        emisor.close();
    }

    /** laConsultaRespondeBaseNoDisponibleEnPocosSegundos cubre la lectura sin transacción */
    @Test
    void laConsultaRespondeBaseNoDisponibleEnPocosSegundos() {
        exigirBaseNoDisponible(cliente -> cliente.obtenerDisponibilidad(
                ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento-1").build()));
    }

    /** laReservaRespondeBaseNoDisponibleEnPocosSegundos cubre la escritura dentro de una transacción */
    @Test
    void laReservaRespondeBaseNoDisponibleEnPocosSegundos() {
        exigirBaseNoDisponible(cliente -> cliente.reservarAsiento(ReservarAsientoRequest.newBuilder()
                .setEventoId("evento-1")
                .setAsientoId("A-1")
                .setRequestId("solicitud-1")
                .build()));
    }

    /** exigirBaseNoDisponible llama como comprador y comprueba el código, la razón y el tiempo de la respuesta */
    private static void exigirBaseNoDisponible(Consumer<InventarioServiceGrpc.InventarioServiceBlockingStub> llamada) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos("comprador")));
        InventarioServiceGrpc.InventarioServiceBlockingStub cliente = InventarioServiceGrpc.newBlockingStub(canal)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras))
                .withDeadlineAfter(PLAZO.toMillis(), TimeUnit.MILLISECONDS);
        long inicio = System.nanoTime();

        StatusRuntimeException falla =
                catchThrowableOfType(StatusRuntimeException.class, () -> llamada.accept(cliente));

        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(razonDe(falla)).isEqualTo("BASE_NO_DISPONIBLE");
        assertThat(Duration.ofNanos(System.nanoTime() - inicio)).isLessThan(ESPERA_MAXIMA);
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
