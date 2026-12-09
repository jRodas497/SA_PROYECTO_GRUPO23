package ticketera.plataforma.configuracion;

import org.springframework.context.annotation.Configuration;

/** RaizDeComposicion es el único lugar donde se ensamblan los módulos de la plataforma, sin beans por ahora */
@Configuration(proxyBeanMethods = false)
public class RaizDeComposicion {
}
