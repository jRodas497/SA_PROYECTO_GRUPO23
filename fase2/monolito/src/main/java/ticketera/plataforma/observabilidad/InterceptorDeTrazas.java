package ticketera.plataforma.observabilidad;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;

/**
 * InterceptorDeTrazas aplica la instrumentación gRPC de OpenTelemetry: lee el traceparent de la metadata, abre el span de
 * servidor como hijo del de quien llama y lo deja activo mientras corre el servicio, así los logs llevan su trace_id. Las
 * sondas de salud y la reflexión no abren spans, porque el kubelet las repite cada pocos segundos y taparían las compras.
 */
@GlobalServerInterceptor
@Order(InterceptorDeTrazas.ORDEN)
public class InterceptorDeTrazas implements ServerInterceptor {

    /** ORDEN lo ubica por fuera de las métricas, para que el span cubra también los rechazos y los logs de la llamada */
    public static final int ORDEN = InterceptorDeMetricas.ORDEN - 1;

    private final ServerInterceptor instrumentacion;

    /** InterceptorDeTrazas crea la instrumentación de servidor sin eventos por mensaje, que no aportan en llamadas unarias */
    public InterceptorDeTrazas(OpenTelemetry openTelemetry) {
        this.instrumentacion = GrpcTelemetry.builder(openTelemetry)
                .setEmitMessageEvents(false)
                .build()
                .createServerInterceptor();
    }

    /** interceptCall deja pasar sin span las llamadas de infraestructura y traza las demás */
    @Override
    public <S, R> ServerCall.Listener<S> interceptCall(
            ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
        if (esDeInfraestructura(llamada.getMethodDescriptor().getServiceName())) {
            return siguiente.startCall(llamada, cabeceras);
        }
        return instrumentacion.interceptCall(llamada, cabeceras, siguiente);
    }

    /** esDeInfraestructura reconoce la salud estándar de gRPC y la reflexión, que no son peticiones del negocio */
    static boolean esDeInfraestructura(String servicio) {
        return servicio != null && (servicio.equals("grpc.health.v1.Health") || servicio.startsWith("grpc.reflection."));
    }
}
