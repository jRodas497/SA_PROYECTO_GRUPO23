package ticketera.plataforma.observabilidad;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.exception.GrpcExceptionHandlerInterceptor;

/** InterceptorDeMetricas cuenta cada llamada gRPC una sola vez por servicio, método y código, y mide cuánto tardó en cerrarse */
@GlobalServerInterceptor
@Order(InterceptorDeMetricas.ORDEN)
public class InterceptorDeMetricas implements ServerInterceptor {

    /** ORDEN lo ubica por fuera del manejo de excepciones, la correlación y la seguridad, para contar también los rechazos */
    public static final int ORDEN = GrpcExceptionHandlerInterceptor.ORDER - 1;

    /** LIMITES son los cortes del histograma de duración */
    private static final Duration[] LIMITES = {Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25),
        Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
        Duration.ofSeconds(1), Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    /** MARGEN_DEL_PLAZO es lo que puede faltarle al plazo del servidor cuando ya venció el del cliente, que empezó a contar antes */
    private static final long MARGEN_DEL_PLAZO = TimeUnit.MILLISECONDS.toNanos(50);

    /** registro es donde se acumulan las métricas */
    private final MeterRegistry registro;

    /** InterceptorDeMetricas recibe el registro de métricas */
    public InterceptorDeMetricas(MeterRegistry registro) {
        this.registro = registro;
    }

    /** interceptCall envuelve la llamada para anotar su final, venga de una respuesta, de una excepción o de una cancelación */
    @Override
    public <S, R> ServerCall.Listener<S> interceptCall(
            ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
        Context contexto = Context.current();
        Medicion medicion = new Medicion(llamada.getMethodDescriptor());

        ServerCall<S, R> medida = new ForwardingServerCall.SimpleForwardingServerCall<>(llamada) {
            /** close anota el código de la respuesta, o la cancelación si el cliente ya no la espera */
            @Override
            public void close(Status estado, Metadata finales) {
                medicion.terminar(contexto.isCancelled() ? deCancelacion(contexto) : estado.getCode());
                super.close(estado, finales);
            }
        };

        ServerCall.Listener<S> oyente = medicion.vigilar(() -> siguiente.startCall(medida, cabeceras));
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(oyente) {
            /** onMessage entrega el mensaje vigilando las excepciones */
            @Override
            public void onMessage(S mensaje) {
                medicion.vigilar(() -> {
                    super.onMessage(mensaje);
                    return null;
                });
            }

            /** onHalfClose ejecuta el método del servicio vigilando las excepciones */
            @Override
            public void onHalfClose() {
                medicion.vigilar(() -> {
                    super.onHalfClose();
                    return null;
                });
            }

            /** onReady avisa que se puede escribir, vigilando las excepciones */
            @Override
            public void onReady() {
                medicion.vigilar(() -> {
                    super.onReady();
                    return null;
                });
            }

            /** onCancel anota la llamada que terminó sin que el servicio la cerrara */
            @Override
            public void onCancel() {
                medicion.terminar(deCancelacion(contexto));
                super.onCancel();
            }

            /** onComplete anota como desconocida la llamada que cerró la biblioteca sin pasar por close */
            @Override
            public void onComplete() {
                medicion.terminar(Status.Code.UNKNOWN);
                super.onComplete();
            }
        };
    }

    /** deCancelacion distingue un plazo vencido de un cliente que desistió antes de tiempo */
    private static Status.Code deCancelacion(Context contexto) {
        Deadline plazo = contexto.getDeadline();
        return plazo != null && plazo.timeRemaining(TimeUnit.NANOSECONDS) <= MARGEN_DEL_PLAZO
                ? Status.Code.DEADLINE_EXCEEDED
                : Status.Code.CANCELLED;
    }

    /** nombre escribe el código como lo hace gRPC en Go, para que las consultas sirvan con todos los servicios */
    private static String nombre(Status.Code codigo) {
        return switch (codigo) {
            case OK -> "OK";
            case CANCELLED -> "Canceled";
            case UNKNOWN -> "Unknown";
            case INVALID_ARGUMENT -> "InvalidArgument";
            case DEADLINE_EXCEEDED -> "DeadlineExceeded";
            case NOT_FOUND -> "NotFound";
            case ALREADY_EXISTS -> "AlreadyExists";
            case PERMISSION_DENIED -> "PermissionDenied";
            case RESOURCE_EXHAUSTED -> "ResourceExhausted";
            case FAILED_PRECONDITION -> "FailedPrecondition";
            case ABORTED -> "Aborted";
            case OUT_OF_RANGE -> "OutOfRange";
            case UNIMPLEMENTED -> "Unimplemented";
            case INTERNAL -> "Internal";
            case UNAVAILABLE -> "Unavailable";
            case DATA_LOSS -> "DataLoss";
            case UNAUTHENTICATED -> "Unauthenticated";
        };
    }

    /** Medicion es el estado de una llamada en curso y garantiza que se anote una sola vez */
    private final class Medicion {

        private final String servicio;
        private final String metodo;
        private final long inicio = System.nanoTime();
        private final AtomicBoolean anotada = new AtomicBoolean();

        /** Medicion toma las etiquetas del descriptor del método, nunca de la petición */
        private Medicion(MethodDescriptor<?, ?> descriptor) {
            this.servicio = descriptor.getServiceName();
            this.metodo = descriptor.getBareMethodName();
        }

        /** vigilar ejecuta un paso de la llamada y, si lanza, la anota como desconocida antes de propagar */
        private <T> T vigilar(Supplier<T> paso) {
            try {
                return paso.get();
            } catch (RuntimeException | Error falla) {
                terminar(Status.Code.UNKNOWN);
                throw falla;
            }
        }

        /** terminar suma la llamada y su duración la primera vez que se la da por cerrada */
        private void terminar(Status.Code codigo) {
            if (!anotada.compareAndSet(false, true)) {
                return;
            }
            Timer.builder("grpc.server.handling")
                    .tags("grpc_service", servicio, "grpc_method", metodo)
                    .serviceLevelObjectives(LIMITES)
                    .register(registro)
                    .record(System.nanoTime() - inicio, TimeUnit.NANOSECONDS);
            registro.counter("grpc.server.handled",
                    "grpc_service", servicio, "grpc_method", metodo, "grpc_code", nombre(codigo)).increment();
        }
    }
}
