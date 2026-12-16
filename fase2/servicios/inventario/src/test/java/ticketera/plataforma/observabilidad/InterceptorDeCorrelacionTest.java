package ticketera.plataforma.observabilidad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;

/** El id de correlación entra por la metadata, está disponible en el servicio, vuelve en la respuesta y queda en el registro */
class InterceptorDeCorrelacionTest {

    private static final Metadata.Key<String> CABECERA =
            Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final AtomicReference<String> vistoPorElServicio = new AtomicReference<>();
    private final AtomicReference<Metadata> cabecerasDeRespuesta = new AtomicReference<>();
    private final AtomicReference<Metadata> finales = new AtomicReference<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(InterceptorDeCorrelacion.class);
    private final ListAppender<ILoggingEvent> registro = new ListAppender<>();

    private volatile Status fallar;
    private Server servidor;
    private ManagedChannel canal;

    @BeforeEach
    void arrancar() throws IOException {
        var servicio = new InventarioServiceGrpc.InventarioServiceImplBase() {
            @Override
            public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
                        StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
                vistoPorElServicio.set(Correlacion.actual());
                if (fallar != null) {
                    respuesta.onError(fallar.asRuntimeException());
                    return;
                }
                respuesta.onNext(ObtenerDisponibilidadResponse.getDefaultInstance());
                respuesta.onCompleted();
            }
        };
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre).directExecutor()
                .addService(ServerInterceptors.intercept(servicio, new InterceptorDeCorrelacion())).build().start();
        canal = InProcessChannelBuilder.forName(nombre).directExecutor().build();
        registro.start();
        logger.addAppender(registro);
    }

    @AfterEach
    void detener() {
        logger.detachAppender(registro);
        canal.shutdownNow();
        servidor.shutdownNow();
    }

    @Test
    void respetaElIdDelCliente() {
        llamar(metadata("pedido-123"));

        assertEquals("pedido-123", vistoPorElServicio.get());
        assertEquals("pedido-123", cabecerasDeRespuesta.get().get(CABECERA));
        assertEquals("pedido-123", registro.list.getFirst().getMDCPropertyMap().get(Correlacion.CLAVE));
        assertNull(Correlacion.actual(), "no debe quedar en el hilo después de la llamada");
    }

    @Test
    void generaUnoSiFalta() {
        llamar(new Metadata());

        assertTrue(vistoPorElServicio.get().length() == 36);
        assertEquals(vistoPorElServicio.get(), cabecerasDeRespuesta.get().get(CABECERA));
    }

    @Test
    void reemplazaUnValorQuePodriaSerUnToken() {
        String token = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.firma";

        llamar(metadata(token));

        assertNotEquals(token, vistoPorElServicio.get());
        assertTrue(registro.list.stream().noneMatch(e -> e.getMDCPropertyMap().containsValue(token)));
    }

    @Test
    void unErrorTambienDevuelveElId() {
        fallar = Status.FAILED_PRECONDITION;

        assertThrows(StatusRuntimeException.class, () -> llamar(metadata("pedido-456")));

        assertEquals("pedido-456", finales.get().get(CABECERA));
    }

    @Test
    void elRegistroNoIncluyeElTokenDeAuthorization() {
        Metadata cabeceras = metadata("pedido-789");
        cabeceras.put(AUTHORIZATION, "Bearer secreto-muy-reconocible");

        llamar(cabeceras);

        assertTrue(registro.list.stream().noneMatch(e ->
                (e.getFormattedMessage() + e.getKeyValuePairs() + e.getMDCPropertyMap()).contains("secreto-muy-reconocible")));
    }

    @Test
    void deduceElModuloDelServicio() {
        assertEquals("inventario", InterceptorDeCorrelacion.modulo("ticketera.v1.InventarioService/ReservarAsiento"));
        assertEquals("inventario-interno",
                InterceptorDeCorrelacion.modulo("ticketera.v1.InventarioInternoService/ConfirmarReserva"));
        assertEquals("plataforma", InterceptorDeCorrelacion.modulo("grpc.health.v1.Health/Check"));
    }

    private static Metadata metadata(String correlacion) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(CABECERA, correlacion);
        return cabeceras;
    }

    private void llamar(Metadata cabeceras) {
        var interceptado = ClientInterceptors.intercept(canal, MetadataUtils.newAttachHeadersInterceptor(cabeceras),
                MetadataUtils.newCaptureMetadataInterceptor(cabecerasDeRespuesta, finales));
        InventarioServiceGrpc.newBlockingStub(interceptado).obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance());
    }
}
