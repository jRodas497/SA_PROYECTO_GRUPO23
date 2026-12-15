package ticketera.plataforma.observabilidad;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ConfiguracionDeObservabilidad registra el interceptor de correlación para todos los servicios gRPC */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeObservabilidad {

    @Bean
    InterceptorDeCorrelacion interceptorDeCorrelacion() {
        return new InterceptorDeCorrelacion();
    }
}
