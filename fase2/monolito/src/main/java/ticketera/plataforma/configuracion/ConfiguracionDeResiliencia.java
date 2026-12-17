package ticketera.plataforma.configuracion;

import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ConfiguracionDeResiliencia crea los registros donde viven los circuitos y los bulkheads de Pagos e Inventario */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeResiliencia {

    /** registroDeCircuitos guarda un circuit breaker por servicio remoto */
    @Bean
    CircuitBreakerRegistry registroDeCircuitos() {
        return CircuitBreakerRegistry.ofDefaults();
    }

    /** registroDeBulkheads guarda un bulkhead por servicio remoto */
    @Bean
    BulkheadRegistry registroDeBulkheads() {
        return BulkheadRegistry.ofDefaults();
    }
}
