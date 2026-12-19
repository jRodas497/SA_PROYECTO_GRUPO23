package ticketera.plataforma.configuracion;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ticketera.plataforma.resiliencia.InterceptorDeLimite;

/** ConfiguracionDeLimite registra el límite de llamadas simultáneas del puerto gRPC público del monolito */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeLimite {

    /** NOMBRE_PUBLICO es el valor de la etiqueta name en las métricas del límite del puerto público */
    static final String NOMBRE_PUBLICO = "monolito-publico";

    /** interceptorDeLimite crea el límite de todos los servicios del puerto público, con un solo contador */
    @Bean
    InterceptorDeLimite interceptorDeLimite(MeterRegistry registro,
            @Value("${ticketera.entrada.concurrentes}") int limite) {
        return new InterceptorDeLimite(limite, registro, NOMBRE_PUBLICO);
    }
}
