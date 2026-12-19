package ticketera.plataforma.observabilidad;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ConfiguracionDeObservabilidad registra los interceptores de correlación y de métricas para todos los servicios gRPC */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeObservabilidad {

    @Bean
    InterceptorDeCorrelacion interceptorDeCorrelacion() {
        return new InterceptorDeCorrelacion();
    }

    /** interceptorDeMetricas crea el interceptor que mide las llamadas de todos los servicios */
    @Bean
    InterceptorDeMetricas interceptorDeMetricas(MeterRegistry registro) {
        return new InterceptorDeMetricas(registro);
    }
}
