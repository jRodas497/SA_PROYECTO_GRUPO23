package ticketera.plataforma.resiliencia;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacion;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;

/** ConfiguracionDeLimiteTest comprueba el valor del límite del puerto público y que uno inválido impide arrancar */
class ConfiguracionDeLimiteTest {

    /** Minima ensambla solo el límite y un registro de métricas */
    @Configuration(proxyBeanMethods = false)
    @Import(ConfiguracionDeLimite.class)
    static class Minima {

        /** registro crea el registro donde el límite publica sus métricas */
        @Bean
        MeterRegistry registro() {
            return new SimpleMeterRegistry();
        }
    }

    /** elLimiteDelPuertoPublicoEsDe64PorDefecto verifica el valor que trae el application.yml del servicio */
    @Test
    void elLimiteDelPuertoPublicoEsDe64PorDefecto() {
        try (ConfigurableApplicationContext contexto = arrancar()) {
            assertThat(limiteDe(contexto)).isEqualTo(64.0);
        }
    }

    /** laPropiedadCambiaElLimite verifica que el valor configurado llega al interceptor */
    @Test
    void laPropiedadCambiaElLimite() {
        String propiedad = "--ticketera.inventario.limite.publico.concurrentes=7";
        try (ConfigurableApplicationContext contexto = arrancar(propiedad)) {
            assertThat(limiteDe(contexto)).isEqualTo(7.0);
        }
    }

    /** unValorMenorQueUnoImpideElArranqueConUnMensajeClaro verifica el cero y los negativos */
    @Test
    void unValorMenorQueUnoImpideElArranqueConUnMensajeClaro() {
        for (String invalido : new String[] {"0", "-5"}) {
            assertThatThrownBy(() -> arrancar("--ticketera.inventario.limite.publico.concurrentes=" + invalido))
                    .hasStackTraceContaining("El límite de llamadas simultáneas debe ser al menos 1 y es "
                            + invalido);
        }
    }

    /** elLimiteVaDespuesDeLaCorrelacionYAntesDeLaSeguridad verifica el orden numérico de los tres interceptores */
    @Test
    void elLimiteVaDespuesDeLaCorrelacionYAntesDeLaSeguridad() {
        assertThat(InterceptorDeLimite.ORDEN)
                .isGreaterThan(InterceptorDeCorrelacion.ORDEN)
                .isLessThan(InterceptorDeSeguridad.ORDEN);
    }

    /** arrancar levanta el contexto mínimo con los argumentos indicados */
    private static ConfigurableApplicationContext arrancar(String... argumentos) {
        return new SpringApplicationBuilder(Minima.class)
                .web(WebApplicationType.NONE)
                .run(argumentos);
    }

    /** limiteDe lee el límite que el interceptor publicó con el nombre del puerto público */
    private static double limiteDe(ConfigurableApplicationContext contexto) {
        return contexto.getBean(MeterRegistry.class)
                .get("ticketera.resiliencia.entrada.limite").tag("name", "inventario-publico").gauge().value();
    }
}
