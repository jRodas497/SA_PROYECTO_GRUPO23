package ticketera.plataforma.resiliencia;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * MetricasDeProtecciones publica lo que resilience4j-micrometer no publica: las llamadas que rechazó el bulkhead de
 * cada protección por estar lleno. Lee el contador de la propia protección y se etiqueta con el nombre del servicio,
 * igual que las series de la librería
 */
public final class MetricasDeProtecciones implements MeterBinder {

    /** RECHAZOS es el nombre del contador de llamadas rechazadas por el bulkhead */
    public static final String RECHAZOS = "ticketera.resiliencia.bulkhead.rechazos";

    private final Supplier<List<ProteccionDeLlamadas>> protecciones;

    /** MetricasDeProtecciones recibe cómo obtener las protecciones que existan, que pueden ser ninguna, una o dos */
    public MetricasDeProtecciones(Supplier<List<ProteccionDeLlamadas>> protecciones) {
        this.protecciones = Objects.requireNonNull(protecciones, "protecciones");
    }

    /** bindTo publica un contador por protección existente y no publica nada si no hay ninguna */
    @Override
    public void bindTo(MeterRegistry registro) {
        for (ProteccionDeLlamadas proteccion : protecciones.get()) {
            FunctionCounter.builder(RECHAZOS, proteccion, ProteccionDeLlamadas::rechazosDelBulkhead)
                    .description("Llamadas que el bulkhead rechazó sin ejecutarlas porque estaba lleno")
                    .tag("name", proteccion.servicio())
                    .register(registro);
        }
    }
}
