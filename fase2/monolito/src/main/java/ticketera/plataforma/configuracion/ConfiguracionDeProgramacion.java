package ticketera.plataforma.configuracion;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** ConfiguracionDeProgramacion activa las tareas programadas de todos los módulos, sin depender de ninguno */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class ConfiguracionDeProgramacion {
}
