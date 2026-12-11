package ticketera.plataforma.idempotencia;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param ttlEnProceso cuánto dura el reclamo de un consumidor que no termina
 * @param ttlProcesado cuánto se recuerda un evento terminado; 7 días es la retención por defecto de Kafka
 */
@ConfigurationProperties("ticketera.idempotencia")
public record PropiedadesDeIdempotencia(
        @DefaultValue("30s") Duration ttlEnProceso,
        @DefaultValue("7d") Duration ttlProcesado) {
}
