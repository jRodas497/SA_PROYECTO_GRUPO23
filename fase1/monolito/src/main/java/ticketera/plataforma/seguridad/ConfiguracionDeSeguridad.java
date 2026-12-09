package ticketera.plataforma.seguridad;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** ConfiguracionDeSeguridad registra las propiedades de la autenticación y la autorización */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PropiedadesDeSeguridad.class)
public class ConfiguracionDeSeguridad {
}
