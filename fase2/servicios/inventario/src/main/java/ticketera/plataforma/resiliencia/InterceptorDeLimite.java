package ticketera.plataforma.resiliencia;

import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.exception.GrpcExceptionHandlerInterceptor;
import ticketera.plataforma.grpc.ErroresGrpc;

/**
 * InterceptorDeLimite atiende como máximo un número de llamadas a la vez y rechaza el resto de inmediato con
 * RESOURCE_EXHAUSTED, sin esperar ni hacer cola; la salud de gRPC no cuenta ni se rechaza, y como bean vale para
 * el puerto público, porque el del puerto interno se crea aparte para que cada puerto lleve su propio contador
 */
@GlobalServerInterceptor
@Order(InterceptorDeLimite.ORDEN)
public class InterceptorDeLimite implements ServerInterceptor {

    /** ORDEN lo ubica después de la correlación y antes de la seguridad, para que el rechazo lleve el id */
    public static final int ORDEN = GrpcExceptionHandlerInterceptor.ORDER + 7;

    /** PREFIJO_SALUD identifica los métodos del protocolo estándar de salud, que no cuentan para el límite */
    private static final String PREFIJO_SALUD = "grpc.health.v1.Health/";

    private final int limite;
    private final AtomicInteger activas = new AtomicInteger();
    private final MetricasDeLimite metricas;

    /** InterceptorDeLimite recibe el máximo, el registro y el nombre de las métricas; el máximo debe ser 1 o más */
    public InterceptorDeLimite(int limite, MeterRegistry registro, String nombre) {
        if (limite < 1) {
            throw new IllegalArgumentException(
                    "El límite de llamadas simultáneas debe ser al menos 1 y es " + limite);
        }
        this.limite = limite;
        this.metricas = new MetricasDeLimite(registro, nombre, limite, activas);
    }

    /** interceptCall deja pasar la salud, rechaza la llamada si no hay lugar y si no la deja correr con su lugar */
    @Override
    public <S, R> ServerCall.Listener<S> interceptCall(
            ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
        if (llamada.getMethodDescriptor().getFullMethodName().startsWith(PREFIJO_SALUD)) {
            return siguiente.startCall(llamada, cabeceras);
        }
        if (!adquirir()) {
            metricas.rechazada();
            StatusRuntimeException saturado = ErroresGrpc.inventarioSaturado();
            Status estado = saturado.getStatus();
            llamada.close(estado, Status.trailersFromThrowable(saturado));
            return new ServerCall.Listener<>() {
            };
        }
        AtomicBoolean devuelto = new AtomicBoolean();
        ServerCall<S, R> conLugar = new ForwardingServerCall.SimpleForwardingServerCall<>(llamada) {
            /** close devuelve el lugar antes de cerrar la llamada, para que el cliente ya lo encuentre libre */
            @Override
            public void close(Status estado, Metadata finales) {
                devolver(devuelto);
                super.close(estado, finales);
            }
        };
        ServerCall.Listener<S> oyente;
        try {
            oyente = siguiente.startCall(conLugar, cabeceras);
        } catch (RuntimeException | Error falla) {
            devolver(devuelto);
            throw falla;
        }
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(oyente) {
            /** onCancel devuelve el lugar de la llamada que terminó sin que el servicio la cerrara */
            @Override
            public void onCancel() {
                devolver(devuelto);
                super.onCancel();
            }

            /** onComplete devuelve el lugar de la llamada que la biblioteca dio por terminada */
            @Override
            public void onComplete() {
                devolver(devuelto);
                super.onComplete();
            }
        };
    }

    /** adquirir toma un lugar sin esperar y devuelve falso si ya se alcanzó el límite */
    boolean adquirir() {
        int actual;
        do {
            actual = activas.get();
            if (actual >= limite) {
                return false;
            }
        } while (!activas.compareAndSet(actual, actual + 1));
        return true;
    }

    /** devolver libera el lugar de una llamada admitida, una sola vez aunque lleguen varios avisos de su final */
    private void devolver(AtomicBoolean devuelto) {
        if (devuelto.compareAndSet(false, true)) {
            activas.decrementAndGet();
        }
    }

    /** activas devuelve cuántas llamadas están en curso */
    int activas() {
        return activas.get();
    }
}
