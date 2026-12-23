package ticketera.anomalias.servicio;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuración del detector ({@code detector.*}).
 *
 * @param servicios     valores de la etiqueta {@code servicio} que se vigilan
 * @param ventana       ventana de rate() en PromQL
 * @param traficoMinimo llamadas por segundo por debajo de las cuales no se puntúa
 * @param mlflow        URL de MLflow; vacía usa el modelo empaquetado
 * @param modelo        nombre del modelo registrado
 * @param alias         alias de la versión en uso
 */
@ConfigurationProperties("detector")
public record Propiedades(String prometheus, Duration plazo, List<String> servicios, String ventana, double traficoMinimo,
        String mlflow, String modelo, String alias) {
}
