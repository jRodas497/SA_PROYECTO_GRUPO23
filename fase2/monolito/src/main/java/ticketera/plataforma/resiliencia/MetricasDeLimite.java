package ticketera.plataforma.resiliencia;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;

/** MetricasDeLimite publica las llamadas en curso, el límite y los rechazos de una entrada, con la etiqueta name */
public final class MetricasDeLimite {

    /** RECHAZOS es el nombre del contador de llamadas que el límite rechazó sin atenderlas */
    public static final String RECHAZOS = "ticketera.resiliencia.entrada.rechazos";

    /** ACTIVAS es el nombre del indicador de llamadas que la entrada está atendiendo en este momento */
    public static final String ACTIVAS = "ticketera.resiliencia.entrada.activas";

    /** LIMITE es el nombre del indicador del máximo de llamadas simultáneas que admite la entrada */
    public static final String LIMITE = "ticketera.resiliencia.entrada.limite";

    private final Counter rechazos;
    private final int limite;

    /** MetricasDeLimite registra las tres series de la entrada y lee las llamadas en curso del contador recibido */
    public MetricasDeLimite(MeterRegistry registro, String nombre, int limite, AtomicInteger activas) {
        this.limite = limite;
        this.rechazos = Counter.builder(RECHAZOS)
                .description("Llamadas que el límite de entrada rechazó sin atenderlas")
                .tag("name", nombre)
                .register(registro);
        Gauge.builder(ACTIVAS, activas, AtomicInteger::get)
                .description("Llamadas que la entrada está atendiendo")
                .tag("name", nombre)
                .register(registro);
        Gauge.builder(LIMITE, this, metricas -> metricas.limite)
                .description("Máximo de llamadas simultáneas que admite la entrada")
                .tag("name", nombre)
                .register(registro);
    }

    /** rechazada suma una llamada rechazada por el límite */
    public void rechazada() {
        rechazos.increment();
    }
}
