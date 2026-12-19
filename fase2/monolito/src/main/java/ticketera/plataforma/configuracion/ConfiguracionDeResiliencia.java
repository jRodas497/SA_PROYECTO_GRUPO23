package ticketera.plataforma.configuracion;

import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRetryMetrics;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ticketera.plataforma.resiliencia.MetricasDeProtecciones;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;

/**
 * ConfiguracionDeResiliencia crea los registros donde viven los circuitos, los bulkheads y los reintentos de Pagos e
 * Inventario, y los enlaza al registro de métricas de Spring Boot
 */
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

    /** registroDeReintentos guarda la política de reintentos de cada servicio remoto */
    @Bean
    RetryRegistry registroDeReintentos() {
        return RetryRegistry.ofDefaults();
    }

    /** metricasDeCircuitos publica el estado y las llamadas de cada circuito, también los que se creen después */
    @Bean
    MeterBinder metricasDeCircuitos(CircuitBreakerRegistry registro) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registro);
    }

    /** metricasDeBulkheads publica los cupos libres y máximos de cada bulkhead */
    @Bean
    MeterBinder metricasDeBulkheads(BulkheadRegistry registro) {
        return TaggedBulkheadMetrics.ofBulkheadRegistry(registro);
    }

    /** metricasDeReintentos publica las llamadas de cada política según si hubo reintento y cómo terminaron */
    @Bean
    MeterBinder metricasDeReintentos(RetryRegistry registro) {
        return TaggedRetryMetrics.ofRetryRegistry(registro);
    }

    /** metricasDeProtecciones publica los rechazos del bulkhead de las protecciones que existan */
    @Bean
    MeterBinder metricasDeProtecciones(ObjectProvider<ProteccionDeLlamadas> protecciones) {
        return new MetricasDeProtecciones(() -> protecciones.orderedStream().toList());
    }
}
