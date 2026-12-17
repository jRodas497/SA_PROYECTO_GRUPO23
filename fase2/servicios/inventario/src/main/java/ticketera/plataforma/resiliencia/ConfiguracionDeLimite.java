package ticketera.plataforma.resiliencia;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** ConfiguracionDeLimite registra el límite de llamadas simultáneas del puerto público */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeLimite {

    /** NOMBRE_PUBLICO es el valor de la etiqueta name en las métricas del límite del puerto público */
    static final String NOMBRE_PUBLICO = "inventario-publico";

    /** interceptorDeLimitePublico crea el límite que se aplica a todos los servicios del puerto público */
    @Bean
    InterceptorDeLimite interceptorDeLimitePublico(MeterRegistry registro,
            @Value("${ticketera.inventario.limite.publico.concurrentes}") int limite) {
        return new InterceptorDeLimite(limite, registro, NOMBRE_PUBLICO);
    }
}
