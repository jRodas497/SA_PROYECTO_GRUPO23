package ticketera.plataforma.observabilidad;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.MethodDescriptor;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;

/**
 * InterceptorDeTrazasCliente aplica la instrumentación gRPC de OpenTelemetry a las llamadas salientes: abre el span de
 * cliente como hijo del span activo y escribe el traceparent en la metadata, así Pagos e Inventario siguen la misma traza
 */
public class InterceptorDeTrazasCliente implements ClientInterceptor {

    private final ClientInterceptor instrumentacion;

    /** InterceptorDeTrazasCliente crea la instrumentación de cliente sin eventos por mensaje */
    public InterceptorDeTrazasCliente(OpenTelemetry openTelemetry) {
        this.instrumentacion = GrpcTelemetry.builder(openTelemetry)
                .setEmitMessageEvents(false)
                .build()
                .createClientInterceptor();
    }

    /** sinExportar crea el interceptor sobre un SDK vacío, para armar los clientes cuando no hay configuración de trazas */
    public static InterceptorDeTrazasCliente sinExportar() {
        return new InterceptorDeTrazasCliente(OpenTelemetry.noop());
    }

    /** interceptCall delega en la instrumentación de OpenTelemetry */
    @Override
    public <S, R> ClientCall<S, R> interceptCall(
            MethodDescriptor<S, R> metodo, CallOptions opciones, Channel siguiente) {
        return instrumentacion.interceptCall(metodo, opciones, siguiente);
    }

    /** sobre devuelve el canal con este interceptor por fuera de los que agregue cada stub */
    public Channel sobre(Channel canal) {
        return ClientInterceptors.intercept(canal, this);
    }
}
