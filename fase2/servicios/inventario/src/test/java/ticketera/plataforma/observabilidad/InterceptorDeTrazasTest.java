package ticketera.plataforma.observabilidad;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;

/** InterceptorDeTrazasTest comprueba que una llamada con traceparent continúa la traza de quien llama */
class InterceptorDeTrazasTest {

    private final TrazasDePrueba trazas = new TrazasDePrueba();
    private final AtomicReference<String> vistoPorElServicio = new AtomicReference<>();
    private Server servidor;
    private ManagedChannel canal;

    /** arrancar levanta en memoria un servicio que anota el trace_id activo y la salud, los dos con el interceptor */
    @BeforeEach
    void arrancar() throws IOException {
        InterceptorDeTrazas interceptor = new InterceptorDeTrazas(trazas.sdk());
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre)
                .addService(ServerInterceptors.intercept(servicio(), interceptor))
                .addService(ServerInterceptors.intercept(new HealthStatusManager().getHealthService(), interceptor))
                .build()
                .start();
        canal = InProcessChannelBuilder.forName(nombre).build();
    }

    /** detener cierra el canal, el servidor y el SDK */
    @AfterEach
    void detener() {
        canal.shutdownNow();
        servidor.shutdownNow();
        trazas.close();
    }

    /** elSpanDeServidorEsHijoDelQueLlama verifica trace_id, padre, tipo y nombre del span */
    @Test
    void elSpanDeServidorEsHijoDelQueLlama() {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER), TrazasDePrueba.TRACEPARENT);

        InventarioServiceGrpc.newBlockingStub(ClientInterceptors.intercept(canal,
                MetadataUtils.newAttachHeadersInterceptor(cabeceras)))
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento-1").build());

        assertThat(trazas.esperarTerminados(1)).singleElement().satisfies(span -> {
            assertThat(span.getName()).isEqualTo("ticketera.v1.InventarioService/ObtenerDisponibilidad");
            assertThat(span.getKind()).isEqualTo(SpanKind.SERVER);
            assertThat(span.getTraceId()).isEqualTo(TrazasDePrueba.TRACE_ID);
            assertThat(span.getParentSpanId()).isEqualTo(TrazasDePrueba.SPAN_PADRE);
        });
        assertThat(vistoPorElServicio.get()).isEqualTo(TrazasDePrueba.TRACE_ID);
    }

    /** sinTraceparentEmpiezaUnaTrazaNueva verifica que una llamada directa también queda trazada */
    @Test
    void sinTraceparentEmpiezaUnaTrazaNueva() {
        InventarioServiceGrpc.newBlockingStub(canal)
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento-1").build());

        assertThat(trazas.esperarTerminados(1)).singleElement().satisfies(span -> {
            assertThat(span.getParentSpanContext().isValid()).isFalse();
            assertThat(span.getTraceId()).isEqualTo(vistoPorElServicio.get());
        });
    }

    /** lasSondasDeSaludNoAbrenSpans verifica que el kubelet no llena Jaeger de trazas sin interés */
    @Test
    void lasSondasDeSaludNoAbrenSpans() {
        HealthGrpc.newBlockingStub(canal).check(HealthCheckRequest.getDefaultInstance());
        InventarioServiceGrpc.newBlockingStub(canal)
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento-1").build());

        assertThat(trazas.esperarTerminados(1)).singleElement().satisfies(span ->
                assertThat(span.getName()).isEqualTo("ticketera.v1.InventarioService/ObtenerDisponibilidad"));
    }

    /** servicio responde vacío y anota el trace_id que ve activo mientras atiende */
    private InventarioServiceGrpc.InventarioServiceImplBase servicio() {
        return new InventarioServiceGrpc.InventarioServiceImplBase() {
            /** obtenerDisponibilidad anota el trace_id y responde una lista vacía */
            @Override
            public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
                    StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
                vistoPorElServicio.set(Span.current().getSpanContext().getTraceId());
                respuesta.onNext(ObtenerDisponibilidadResponse.getDefaultInstance());
                respuesta.onCompleted();
            }
        };
    }
}
