package ticketera.plataforma.observabilidad;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;

/** InterceptorDeCorrelacionCliente copia la correlación en curso al header x-correlation-id de cada llamada saliente */
public class InterceptorDeCorrelacionCliente implements ClientInterceptor {

    /** CLAVE es el header de la metadata en el que viaja la correlación */
    private static final Metadata.Key<String> CLAVE =
            Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);

    /** interceptCall lee la correlación del hilo que hace la llamada y la agrega a la metadata si hay un flujo abierto */
    @Override
    public <S, R> ClientCall<S, R> interceptCall(
            MethodDescriptor<S, R> metodo, CallOptions opciones, Channel siguiente) {
        String correlacion = Correlacion.actual();
        return new ForwardingClientCall.SimpleForwardingClientCall<>(siguiente.newCall(metodo, opciones)) {
            /** start envía la correlación junto con el resto de la metadata */
            @Override
            public void start(ClientCall.Listener<R> oyente, Metadata cabeceras) {
                if (correlacion != null) {
                    cabeceras.put(CLAVE, correlacion);
                }
                super.start(oyente, cabeceras);
            }
        };
    }
}
