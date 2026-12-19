package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import io.grpc.ClientInterceptors;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacion;
import ticketera.plataforma.seguridad.RegistroCapturado;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerReservaVigenteRequest;
import ticketera.v1.ReservarAsientoRequest;

/** PuertosDelServicioTest arranca el servicio sin base y comprueba qué atiende cada puerto */
class PuertosDelServicioTest {

    private static ConfigurableApplicationContext contexto;
    private static ManagedChannel publico;
    private static ManagedChannel interno;

    /** arrancar levanta la aplicación con los dos puertos libres y abre un canal a cada uno */
    @BeforeAll
    static void arrancar() {
        contexto = new SpringApplicationBuilder(Aplicacion.class).run(argumentos(0));
        publico = canal(contexto.getBean(GrpcServerLifecycle.class).getPort());
        interno = canal(contexto.getBean(ServidorInterno.class).puerto());
    }

    /** detener cierra los canales y la aplicación */
    @AfterAll
    static void detener() {
        publico.shutdownNow();
        interno.shutdownNow();
        contexto.close();
    }

    /** elPuertoInternoNoPideTokenYRegistraSuModulo verifica la llamada anónima, el id devuelto y la etiqueta del registro */
    @Test
    void elPuertoInternoNoPideTokenYRegistraSuModulo() {
        Metadata.Key<String> clave = Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);
        Metadata salida = new Metadata();
        salida.put(clave, "interno-1");
        AtomicReference<Metadata> cabeceras = new AtomicReference<>();
        AtomicReference<Metadata> finales = new AtomicReference<>();
        var cliente = InventarioInternoServiceGrpc.newBlockingStub(ClientInterceptors.intercept(interno,
                MetadataUtils.newAttachHeadersInterceptor(salida),
                MetadataUtils.newCaptureMetadataInterceptor(cabeceras, finales)));

        try (RegistroCapturado registro = new RegistroCapturado("ticketera.plataforma.observabilidad")) {
            StatusRuntimeException falla = catchThrowableOfType(StatusRuntimeException.class,
                    () -> cliente.confirmarReserva(ConfirmarReservaRequest.newBuilder()
                            .setReservaId(UUID.randomUUID().toString())
                            .setOrdenId(UUID.randomUUID().toString())
                            .build()));

            assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
            assertThat(razonDe(falla)).isEqualTo("BASE_NO_DISPONIBLE");
            assertThat(finales.get().get(clave)).isEqualTo("interno-1");
            ILoggingEvent cierre = registro.todos().stream()
                    .filter(evento -> evento.getLoggerName().equals(InterceptorDeCorrelacion.class.getName()))
                    .findFirst()
                    .orElseThrow();
            assertThat(cierre.getKeyValuePairs())
                    .anySatisfy(par -> {
                        assertThat(par.key).isEqualTo("modulo");
                        assertThat(par.value).isEqualTo("inventario-interno");
                    });
        }
    }

    /** elPuertoPublicoNoAtiendeLasOperacionesInternas verifica que ninguna de las tres existe en el puerto público */
    @Test
    void elPuertoPublicoNoAtiendeLasOperacionesInternas() {
        var cliente = InventarioInternoServiceGrpc.newBlockingStub(publico);

        exigirSinImplementar(() -> cliente.obtenerReservaVigente(ObtenerReservaVigenteRequest.getDefaultInstance()));
        exigirSinImplementar(() -> cliente.confirmarReserva(ConfirmarReservaRequest.getDefaultInstance()));
        exigirSinImplementar(() -> cliente.liberarReserva(LiberarReservaRequest.getDefaultInstance()));
    }

    /** elPuertoInternoNoAtiendeElServicioPublico verifica que la reserva de asientos solo existe en el puerto público */
    @Test
    void elPuertoInternoNoAtiendeElServicioPublico() {
        var cliente = InventarioServiceGrpc.newBlockingStub(interno);

        exigirSinImplementar(() -> cliente.obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance()));
        exigirSinImplementar(() -> cliente.reservarAsiento(ReservarAsientoRequest.getDefaultInstance()));
    }

    /** siElPuertoInternoEstaOcupadoElArranqueFalla verifica que la aplicación no queda a medias */
    @Test
    void siElPuertoInternoEstaOcupadoElArranqueFalla() throws IOException {
        try (ServerSocket ocupado = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertThatThrownBy(() -> new SpringApplicationBuilder(Aplicacion.class)
                    .run(argumentos(ocupado.getLocalPort())))
                    .hasStackTraceContaining("No se pudo abrir el puerto gRPC interno " + ocupado.getLocalPort());
        }
    }

    /** argumentos arma la configuración sin base, con el puerto interno indicado */
    private static String[] argumentos(int puertoInterno) {
        return new ArrayList<>(List.of(
                "--spring.grpc.server.address=127.0.0.1",
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=" + puertoInterno,
                "--POSTGRES_HOST=127.0.0.1",
                "--POSTGRES_PUERTO=1",
                "--POSTGRES_USUARIO=valor",
                "--POSTGRES_CONTRASENA=valor",
                "--POSTGRES_BASE=valor")).toArray(String[]::new);
    }

    /** exigirSinImplementar comprueba que el puerto no conoce el método llamado */
    private static void exigirSinImplementar(Runnable llamada) {
        assertThatThrownBy(llamada::run)
                .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED));
    }

    /** razonDe extrae la razón del ErrorInfo de una respuesta de error */
    private static String razonDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetails(0).unpack(ErrorInfo.class).getReason();
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
    }

    /** canal abre un cliente sin cifrado hacia un puerto local */
    private static ManagedChannel canal(int puerto) {
        return Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
    }
}
