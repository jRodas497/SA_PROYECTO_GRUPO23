package ticketera.plataforma.idempotencia;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/** ConfiguracionDeIdempotencia registra el deduplicador que usan los consumidores de todos los módulos */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PropiedadesDeIdempotencia.class)
public class ConfiguracionDeIdempotencia {

    @Bean
    ConsumidorIdempotente consumidorIdempotente(StringRedisTemplate redis, PropiedadesDeIdempotencia propiedades) {
        return new ConsumidorIdempotente(redis, propiedades.ttlEnProceso(), propiedades.ttlProcesado());
    }
}
