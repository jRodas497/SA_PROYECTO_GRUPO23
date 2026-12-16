package ticketera.plataforma.seguridad;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ConfiguracionDeSeguridad registra las propiedades, el validador y el interceptor de la autenticación y la autorización */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PropiedadesDeSeguridad.class)
public class ConfiguracionDeSeguridad {

    /** validadorDeToken crea el validador con las propiedades configuradas */
    @Bean
    ValidadorDeToken validadorDeToken(PropiedadesDeSeguridad propiedades) {
        return new ValidadorDeToken(propiedades);
    }

    /** interceptorDeSeguridad crea el interceptor que se aplica a todos los servicios gRPC */
    @Bean
    InterceptorDeSeguridad interceptorDeSeguridad(ValidadorDeToken validador) {
        return new InterceptorDeSeguridad(validador);
    }
}
