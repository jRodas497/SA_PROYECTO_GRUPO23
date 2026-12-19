package ticketera.plataforma.observabilidad;

import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.exception.GrpcExceptionHandlerInterceptor;

/**
 * Toma el x-correlation-id de la metadata (o genera uno), lo deja disponible durante toda la llamada, lo devuelve en la
 * respuesta y escribe una línea por llamada. Nunca registra la metadata ni los mensajes, así que no ve tokens.
 */
@GlobalServerInterceptor
@Order(InterceptorDeCorrelacion.ORDEN)
public class InterceptorDeCorrelacion implements ServerInterceptor {

    /** ORDEN lo ubica antes que la seguridad, para que los rechazos también lleven el id */
    public static final int ORDEN = GrpcExceptionHandlerInterceptor.ORDER + 5;

    private static final Metadata.Key<String> CLAVE =
            Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);

    private static final Logger LOG = LoggerFactory.getLogger(InterceptorDeCorrelacion.class);

    @Override
    public <S, R> ServerCall.Listener<S> interceptCall(
            ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
        String id = Correlacion.normalizar(cabeceras.get(CLAVE));
        String metodo = llamada.getMethodDescriptor().getFullMethodName();
        long inicio = System.nanoTime();

        ServerCall<S, R> conCorrelacion = new ForwardingServerCall.SimpleForwardingServerCall<>(llamada) {
            private boolean cabecerasEnviadas;

            @Override
            public void sendHeaders(Metadata respuesta) {
                respuesta.put(CLAVE, id);
                cabecerasEnviadas = true;
                super.sendHeaders(respuesta);
            }

            @Override
            public void close(Status estado, Metadata finales) {
                if (!cabecerasEnviadas) {
                    finales.put(CLAVE, id);
                }
                try (var ambito = Correlacion.abrir(id)) {
                    registrar(metodo, estado.getCode(), inicio);
                }
                super.close(estado, finales);
            }
        };

        ServerCall.Listener<S> oyente;
        try (var ambito = Correlacion.abrir(id)) {
            oyente = siguiente.startCall(conCorrelacion, cabeceras);
        }
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(oyente) {
            @Override
            public void onMessage(S mensaje) {
                try (var ambito = Correlacion.abrir(id)) {
                    super.onMessage(mensaje);
                }
            }

            @Override
            public void onHalfClose() {
                try (var ambito = Correlacion.abrir(id)) {
                    try {
                        super.onHalfClose();
                    } catch (RuntimeException falla) {
                        LOG.atError().addKeyValue("modulo", modulo(metodo)).addKeyValue("operacion", metodo)
                                .addKeyValue("resultado", "EXCEPCION").setCause(falla).log("Llamada gRPC con excepción");
                        throw falla;
                    }
                }
            }

            @Override
            public void onCancel() {
                try (var ambito = Correlacion.abrir(id)) {
                    super.onCancel();
                }
            }

            @Override
            public void onComplete() {
                try (var ambito = Correlacion.abrir(id)) {
                    super.onComplete();
                }
            }
        };
    }

    /** registrar escribe el resultado de la llamada; las consultas de salud van en DEBUG para no llenar el registro */
    private static void registrar(String metodo, Status.Code codigo, long inicio) {
        Level nivel = metodo.startsWith("grpc.health.v1.") ? Level.DEBUG
                : switch (codigo) {
                    case INTERNAL, UNKNOWN, UNAVAILABLE, DATA_LOSS, DEADLINE_EXCEEDED -> Level.ERROR;
                    default -> Level.INFO;
                };
        LOG.atLevel(nivel)
                .addKeyValue("modulo", modulo(metodo))
                .addKeyValue("operacion", metodo)
                .addKeyValue("resultado", codigo.name())
                .addKeyValue("duracionMs", (System.nanoTime() - inicio) / 1_000_000)
                .log("Llamada gRPC terminada");
    }

    /** modulo deduce el módulo del nombre del servicio, por ejemplo ticketera.v1.InventarioInternoService es inventario-interno */
    static String modulo(String metodo) {
        if (!metodo.startsWith("ticketera.v1.")) {
            return "plataforma";
        }
        String servicio = metodo.substring("ticketera.v1.".length(), metodo.indexOf('/'));
        return servicio.replace("Service", "")
                .replaceAll("(?<=[a-z])(?=[A-Z])", "-")
                .toLowerCase(java.util.Locale.ROOT);
    }
}
