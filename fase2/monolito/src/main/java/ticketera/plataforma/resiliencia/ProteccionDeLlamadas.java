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
 * ProteccionDeLlamadas protege las llamadas a un servicio remoto con un bulkhead y un circuit breaker. Traduce el
 * circuito abierto y el bulkhead lleno a la excepción de falta de respuesta del servicio, registra una sola vez cada
 * llamada que falló y cada cambio de estado del circuito, y cuenta los rechazos del bulkhead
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
    private final Predicate<Throwable> resultadoDeNegocio;
    private final FabricaDeSinRespuesta sinRespuesta;
    private final LongAdder rechazosDelBulkhead = new LongAdder();
    private volatile boolean cerrada;

    /**
     * ProteccionDeLlamadas recibe el nombre del servicio, sus parámetros, los registros donde se crean el circuito y
     * el bulkhead, qué excepciones son un resultado de negocio que no cuenta como falla y cómo se crea la excepción
     * de falta de respuesta
     */
    public ProteccionDeLlamadas(String servicio, ParametrosDeResiliencia parametros, CircuitBreakerRegistry circuitos,
            BulkheadRegistry bulkheads, Predicate<Throwable> resultadoDeNegocio, FabricaDeSinRespuesta sinRespuesta) {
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
        this.circuito.getEventPublisher().onStateTransition(this::registrarTransicion);
    }

    /**
     * ejecutar corre la llamada dentro del bulkhead y del circuito. Con el circuito abierto o el bulkhead lleno no
     * llama al servicio y lanza la excepción de falta de respuesta; una falla que cuenta para el circuito se registra
     * una sola vez y se relanza igual
     */
    public <T> T ejecutar(String operacion, Supplier<T> llamada) {
        try {
            return protegida(llamada);
        } catch (CallNotPermittedException abierto) {
            throw sinRespuesta.crear(operacion, Status.Code.UNAVAILABLE, abierto);
        } catch (BulkheadFullException lleno) {
            rechazosDelBulkhead.increment();
            throw sinRespuesta.crear(operacion, Status.Code.RESOURCE_EXHAUSTED, lleno);
        } catch (RuntimeException falla) {
            if (!resultadoDeNegocio.test(falla)) {
                registrarFalla(operacion, falla);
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

    /** protegida pasa la llamada por el bulkhead y, dentro de él, por el circuito */
    private <T> T protegida(Supplier<T> llamada) {
        return Bulkhead.decorateSupplier(bulkhead, CircuitBreaker.decorateSupplier(circuito, llamada)).get();
    }

    /** registrarFalla escribe un WARN sin traza con la operación, el código y el estado del circuito */
    private void registrarFalla(String operacion, RuntimeException falla) {
        LOG.atWarn()
                .addKeyValue("servicio", servicio)
                .addKeyValue("operacion", operacion)
                .addKeyValue("codigo", codigoDe(falla))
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
