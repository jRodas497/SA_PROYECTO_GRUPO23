package ticketera.plataforma.observabilidad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.v1.CobrarOrdenRequest;
import ticketera.v1.CobrarOrdenResponse;
import ticketera.v1.PagosServiceGrpc;

/**
 * TrazasEntreServiciosTest comprueba que una llamada del monolito a otro servicio sale con traceparent y que el otro lado
 * continúa la misma traza, junto con el header de correlación
 */
class TrazasEntreServiciosTest {

    /** TRACEPARENT es la metadata que lee el servidor de prueba */
    private static final Metadata.Key<String> TRACEPARENT =
            Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);

    /** CORRELACION es el header de correlación que lee el servidor de prueba */
    private static final Metadata.Key<String> CORRELACION =
            Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);

    private final TrazasDePrueba trazas = new TrazasDePrueba();
    private final AtomicReference<String> traceparentRecibido = new AtomicReference<>();
    private final AtomicReference<String> correlacionRecibida = new AtomicReference<>();
    private Server servidor;
    private ManagedChannel canal;

    /** arrancar levanta en memoria un Pagos falso con el interceptor de servidor y uno que anota la metadata */
    @BeforeEach
    void arrancar() throws IOException {
        ServerInterceptor anotador = new ServerInterceptor() {
            /** interceptCall guarda el traceparent y la correlación que llegaron */
            @Override
            public <S, R> ServerCall.Listener<S> interceptCall(
                    ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
                traceparentRecibido.set(cabeceras.get(TRACEPARENT));
                correlacionRecibida.set(cabeceras.get(CORRELACION));
                return siguiente.startCall(llamada, cabeceras);
            }
        };
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre)
                .addService(ServerInterceptors.intercept(pagos(), new InterceptorDeTrazas(trazas.sdk()), anotador))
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

    /** laLlamadaSalienteContinuaLaTraza verifica padre, tipo y traceparent de los spans de cliente y servidor */
    @Test
    void laLlamadaSalienteContinuaLaTraza() {
        InterceptorDeTrazasCliente cliente = new InterceptorDeTrazasCliente(trazas.sdk());
        Span crearOrden = trazas.sdk().getTracer("prueba").spanBuilder("CrearOrden").startSpan();
        try (Scope activo = crearOrden.makeCurrent();
                Correlacion.Ambito correlacion = Correlacion.abrir("corr-compra-1")) {
            PagosServiceGrpc.newBlockingStub(cliente.sobre(canal))
                    .withInterceptors(new InterceptorDeCorrelacionCliente())
                    .cobrarOrden(CobrarOrdenRequest.newBuilder().setOrdenId("orden-1").build());
        } finally {
            crearOrden.end();
        }

        List<SpanData> terminados = trazas.esperarTerminados(3);
        SpanData deCliente = buscar(terminados, SpanKind.CLIENT);
        SpanData deServidor = buscar(terminados, SpanKind.SERVER);
        String traza = crearOrden.getSpanContext().getTraceId();
        assertEquals("ticketera.v1.PagosService/CobrarOrden", deCliente.getName());
        assertEquals(traza, deCliente.getTraceId());
        assertEquals(crearOrden.getSpanContext().getSpanId(), deCliente.getParentSpanId());
        assertEquals(traza, deServidor.getTraceId());
        assertEquals(deCliente.getSpanId(), deServidor.getParentSpanId());
        assertTrue(traceparentRecibido.get().startsWith("00-" + traza + "-" + deCliente.getSpanId() + "-"),
                traceparentRecibido.get());
        assertEquals("corr-compra-1", correlacionRecibida.get());
    }

    /** sinInterceptorDeClienteNoViajaLaTraza verifica que el traceparent lo pone este interceptor y no otro */
    @Test
    void sinInterceptorDeClienteNoViajaLaTraza() {
        Span crearOrden = trazas.sdk().getTracer("prueba").spanBuilder("CrearOrden").startSpan();
        try (Scope activo = crearOrden.makeCurrent()) {
            PagosServiceGrpc.newBlockingStub(canal)
                    .cobrarOrden(CobrarOrdenRequest.newBuilder().setOrdenId("orden-1").build());
        } finally {
            crearOrden.end();
        }

        assertNull(traceparentRecibido.get());
    }

    /** buscar devuelve el único span del tipo pedido */
    private static SpanData buscar(List<SpanData> spans, SpanKind tipo) {
        List<SpanData> delTipo = spans.stream().filter(span -> span.getKind() == tipo).toList();
        assertEquals(1, delTipo.size(), spans.toString());
        return delTipo.getFirst();
    }

    /** pagos responde cada cobro con una respuesta vacía */
    private static PagosServiceGrpc.PagosServiceImplBase pagos() {
        return new PagosServiceGrpc.PagosServiceImplBase() {
            /** cobrarOrden responde sin datos */
            @Override
            public void cobrarOrden(CobrarOrdenRequest peticion, StreamObserver<CobrarOrdenResponse> respuesta) {
                respuesta.onNext(CobrarOrdenResponse.getDefaultInstance());
                respuesta.onCompleted();
            }
        };
    }
}
