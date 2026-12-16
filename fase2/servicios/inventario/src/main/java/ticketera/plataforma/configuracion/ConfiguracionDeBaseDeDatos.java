package ticketera.plataforma.configuracion;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** ConfiguracionDeBaseDeDatos detiene el arranque si faltan las variables de conexión con PostgreSQL */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeBaseDeDatos {

    /** exigirVariablesDeBaseDeDatos valida las variables antes de que se cree cualquier bean que use la base */
    @Bean
    static BeanFactoryPostProcessor exigirVariablesDeBaseDeDatos(Environment entorno) {
        VariablesDeBaseDeDatos.exigir(entorno);
        return fabrica -> { };
    }
}
