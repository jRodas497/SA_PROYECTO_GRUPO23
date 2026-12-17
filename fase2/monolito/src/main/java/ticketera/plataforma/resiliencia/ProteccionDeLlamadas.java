package ticketera.plataforma.resiliencia;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnStateTransitionEvent;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;

/**
 * ProteccionDeLlamadas protege las llamadas a un servicio remoto con reintentos, un bulkhead y un circuit breaker. Cada
 * intento pasa por el bulkhead y por el circuito. Traduce el circuito abierto y el bulkhead lleno a la excepción de
 * falta de respuesta del servicio, registra una sola vez cada llamada que falló y cada cambio de estado del circuito, y
 * cuenta los rechazos del bulkhead
 */
public final class ProteccionDeLlamadas {

    /** LOG registra las llamadas que fallaron y los cambios de estado del circuito */
    private static final Logger LOG = LoggerFactory.getLogger(ProteccionDeLlamadas.class);

    /** FabricaDeSinRespuesta crea la excepción que dice que el servicio no dio un resultado */
    @FunctionalInterface
    public interface FabricaDeSinRespuesta {

        /** crear arma la excepción con la operación, el código gRPC equivalente y la causa */
        RuntimeException crear(String operacion, Status.Code codigo, Throwable causa);
    }

    private final String servicio;
    private final CircuitBreaker circuito;
    private final Bulkhead bulkhead;
    private final Retry reintentos;
    private final Predicate<Throwable> resultadoDeNegocio;
    private final FabricaDeSinRespuesta sinRespuesta;
    private final LongAdder rechazosDelBulkhead = new LongAdder();
    private volatile boolean cerrada;

    /** Seguimiento lleva la cuenta de los intentos que llegaron al servicio y la última falla real de la llamada */
    private static final class Seguimiento {

        private int intentos;
        private Throwable ultimaFalla;
    }

    /**
     * ProteccionDeLlamadas recibe el nombre del servicio, sus parámetros, los registros donde se crean el circuito, el
     * bulkhead y los reintentos, qué excepciones son un resultado de negocio que no cuenta como falla, cuáles se
     * pueden reintentar y cómo se crea la excepción de falta de respuesta
     */
    public ProteccionDeLlamadas(String servicio, ParametrosDeResiliencia parametros, CircuitBreakerRegistry circuitos,
            BulkheadRegistry bulkheads, RetryRegistry registroDeReintentos, Predicate<Throwable> resultadoDeNegocio,
            Predicate<Throwable> reintentable, FabricaDeSinRespuesta sinRespuesta) {
        Objects.requireNonNull(reintentable, "reintentable");
        this.servicio = Objects.requireNonNull(servicio, "servicio");
        this.resultadoDeNegocio = Objects.requireNonNull(resultadoDeNegocio, "resultadoDeNegocio");
        this.sinRespuesta = Objects.requireNonNull(sinRespuesta, "sinRespuesta");
        this.circuito = circuitos.circuitBreaker(servicio, CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(parametros.ventana())
                .minimumNumberOfCalls(parametros.minimoLlamadas())
                .failureRateThreshold(parametros.umbralFallas())
                .slowCallRateThreshold(parametros.umbralLentas())
                .slowCallDurationThreshold(parametros.llamadaLenta())
                .waitDurationInOpenState(parametros.esperaAbierto())
                .permittedNumberOfCallsInHalfOpenState(parametros.llamadasPrueba())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .recordException(falla -> !resultadoDeNegocio.test(falla))
                .build());
        this.bulkhead = bulkheads.bulkhead(servicio, BulkheadConfig.custom()
                .maxConcurrentCalls(parametros.concurrentes())
                .maxWaitDuration(parametros.esperaBulkhead())
                .build());
        this.reintentos = registroDeReintentos.retry(servicio, RetryConfig.custom()
                .maxAttempts(parametros.intentosMaximos())
                .intervalFunction(intervaloDeReintentos(parametros))
                .retryOnException(falla -> !esRechazoLocal(falla) && reintentable.test(falla))
                .failAfterMaxAttempts(false)
                .build());
        this.circuito.getEventPublisher().onStateTransition(this::registrarTransicion);
    }

    /**
     * ejecutar corre la llamada con reintentos y, en cada intento, dentro del bulkhead y del circuito. Con el circuito
     * abierto o el bulkhead lleno no llama al servicio, no reintenta y lanza la excepción de falta de respuesta; una
     * llamada que termina fallando se registra una sola vez al acabar los intentos y se relanza igual
     */
    public <T> T ejecutar(String operacion, Supplier<T> llamada) {
        Seguimiento seguimiento = new Seguimiento();
        try {
            return reintentos.executeSupplier(() -> intento(seguimiento, llamada));
        } catch (CallNotPermittedException abierto) {
            registrarFallaPrevia(operacion, seguimiento);
            throw sinRespuesta.crear(operacion, Status.Code.UNAVAILABLE, abierto);
        } catch (BulkheadFullException lleno) {
            rechazosDelBulkhead.increment();
            registrarFallaPrevia(operacion, seguimiento);
            throw sinRespuesta.crear(operacion, Status.Code.RESOURCE_EXHAUSTED, lleno);
        } catch (RuntimeException falla) {
            if (!resultadoDeNegocio.test(falla)) {
                registrarFalla(operacion, falla, seguimiento.intentos);
            }
            throw falla;
        }
    }

    /** ejecutarSinResultado corre una llamada que no devuelve nada con la misma protección que ejecutar */
    public void ejecutarSinResultado(String operacion, Runnable llamada) {
        ejecutar(operacion, () -> {
            llamada.run();
            return null;
        });
    }

    /** disponible indica si el circuito deja pasar llamadas: es falso solo con el circuito abierto */
    public boolean disponible() {
        CircuitBreaker.State estado = circuito.getState();
        return estado != CircuitBreaker.State.OPEN && estado != CircuitBreaker.State.FORCED_OPEN;
    }

    /** estadoDelCircuito devuelve el estado actual del circuito */
    public CircuitBreaker.State estadoDelCircuito() {
        return circuito.getState();
    }

    /** rechazosDelBulkhead devuelve cuántas llamadas rechazó el bulkhead por estar lleno desde que arrancó */
    public long rechazosDelBulkhead() {
        return rechazosDelBulkhead.sum();
    }

    /** servicio devuelve el nombre con que se registran el circuito y el bulkhead */
    public String servicio() {
        return servicio;
    }

    /** cerrar deja de registrar cambios de estado y cancela la transición automática que haya pendiente */
    public void cerrar() {
        cerrada = true;
        circuito.reset();
    }

    /** intervaloDeReintentos arma la espera exponencial con jitter que se aplica entre un intento y el siguiente */
    public static IntervalFunction intervaloDeReintentos(ParametrosDeResiliencia parametros) {
        return IntervalFunction.ofExponentialRandomBackoff(
                parametros.esperaInicial().toMillis(), parametros.multiplicador(), parametros.jitter());
    }

    /** intento pasa la llamada por el bulkhead y el circuito, cuenta si llegó a ejecutarse y guarda su falla real */
    private <T> T intento(Seguimiento seguimiento, Supplier<T> llamada) {
        Supplier<T> contada = () -> {
            seguimiento.intentos++;
            return llamada.get();
        };
        try {
            return Bulkhead.decorateSupplier(bulkhead, CircuitBreaker.decorateSupplier(circuito, contada)).get();
        } catch (RuntimeException falla) {
            if (!esRechazoLocal(falla) && !resultadoDeNegocio.test(falla)) {
                seguimiento.ultimaFalla = falla;
            }
            throw falla;
        }
    }

    /** esRechazoLocal indica si la falla es el circuito abierto o el bulkhead lleno y no una respuesta del servicio */
    private static boolean esRechazoLocal(Throwable falla) {
        return falla instanceof CallNotPermittedException || falla instanceof BulkheadFullException;
    }

    /** registrarFallaPrevia escribe el WARN de un rechazo local solo si antes hubo una falla real del servicio */
    private void registrarFallaPrevia(String operacion, Seguimiento seguimiento) {
        if (seguimiento.ultimaFalla != null) {
            registrarFalla(operacion, seguimiento.ultimaFalla, seguimiento.intentos);
        }
    }

    /** registrarFalla escribe un WARN sin traza con la operación, el código, los intentos y el estado del circuito */
    private void registrarFalla(String operacion, Throwable falla, int intentos) {
        LOG.atWarn()
                .addKeyValue("servicio", servicio)
                .addKeyValue("operacion", operacion)
                .addKeyValue("codigo", codigoDe(falla))
                .addKeyValue("intentos", intentos)
                .addKeyValue("circuito", circuito.getState().name())
                .log("Falló una llamada protegida");
    }

    /** registrarTransicion escribe un WARN cuando el circuito se abre y un INFO en los demás cambios */
    private void registrarTransicion(CircuitBreakerOnStateTransitionEvent evento) {
        if (cerrada) {
            return;
        }
        CircuitBreaker.State destino = evento.getStateTransition().getToState();
        LoggingEventBuilder registro = destino == CircuitBreaker.State.OPEN ? LOG.atWarn() : LOG.atInfo();
        registro.addKeyValue("servicio", servicio)
                .addKeyValue("desde", evento.getStateTransition().getFromState().name())
                .addKeyValue("circuito", destino.name())
                .log("Cambió el estado del circuito");
    }

    /** codigoDe busca en la falla y sus causas el código gRPC con que respondió el servicio */
    private static String codigoDe(Throwable falla) {
        for (Throwable actual = falla; actual != null; actual = actual.getCause()) {
            if (actual instanceof StatusRuntimeException estado) {
                return estado.getStatus().getCode().name();
            }
            if (actual.getCause() == actual) {
                break;
            }
        }
        return "SIN_CODIGO";
    }
}
