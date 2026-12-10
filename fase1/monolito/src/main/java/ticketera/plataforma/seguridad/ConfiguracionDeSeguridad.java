package ticketera.plataforma.seguridad;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ConfiguracionDeSeguridad registra las propiedades y el validador de la autenticación */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PropiedadesDeSeguridad.class)
public class ConfiguracionDeSeguridad {

    /** validadorDeToken crea el validador con las propiedades configuradas */
    @Bean
    ValidadorDeToken validadorDeToken(PropiedadesDeSeguridad propiedades) {
        return new ValidadorDeToken(propiedades);
    }
}
