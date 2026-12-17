package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacion;
import ticketera.plataforma.resiliencia.InterceptorDeLimite;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;

/** ConfiguracionDeLimiteTest comprueba el valor del límite del puerto público y que uno inválido impide arrancar */
class ConfiguracionDeLimiteTest {

    /** PROPIEDAD es la propiedad que fija las llamadas simultáneas del puerto público */
    private static final String PROPIEDAD = "ticketera.entrada.concurrentes";

    /** elLimiteDelPuertoPublicoEsDe64PorDefecto verifica el valor que trae el application.yml del monolito */
    @Test
    void elLimiteDelPuertoPublicoEsDe64PorDefecto() throws IOException {
        MutablePropertySources fuentes = new MutablePropertySources();
        new YamlPropertySourceLoader().load("monolito", new ClassPathResource("application.yml"))
                .forEach(fuentes::addLast);
        PropertySourcesPropertyResolver archivo = new PropertySourcesPropertyResolver(fuentes);

        assertEquals("64", archivo.getProperty(PROPIEDAD));
    }

    /** laPropiedadCambiaElLimiteYLoPublicaConElNombreDelPuerto verifica que el valor llega al interceptor */
    @Test
    void laPropiedadCambiaElLimiteYLoPublicaConElNombreDelPuerto() {
        try (AnnotationConfigApplicationContext contexto = arrancar("7")) {
            assertEquals(1, contexto.getBeansOfType(InterceptorDeLimite.class).size());
            assertEquals(7.0, contexto.getBean(MeterRegistry.class)
                    .get("ticketera.resiliencia.entrada.limite").tag("name", "monolito-publico").gauge().value());
        }
    }

    /** unValorMenorQueUnoImpideElArranqueConUnMensajeClaro verifica el cero y los negativos */
    @Test
    void unValorMenorQueUnoImpideElArranqueConUnMensajeClaro() {
        for (String invalido : new String[] {"0", "-5"}) {
            Throwable falla = assertThrows(RuntimeException.class, () -> arrancar(invalido).close());
            String esperado = "El límite de llamadas simultáneas debe ser al menos 1 y es " + invalido;
            boolean conMensaje = false;
            for (Throwable causa = falla; causa != null; causa = causa.getCause()) {
                conMensaje |= esperado.equals(causa.getMessage());
            }
            assertTrue(conMensaje, falla.toString());
        }
    }

    /** elLimiteVaDespuesDeLaCorrelacionYAntesDeLaSeguridad verifica el orden numérico de los tres interceptores */
    @Test
    void elLimiteVaDespuesDeLaCorrelacionYAntesDeLaSeguridad() {
        assertTrue(InterceptorDeLimite.ORDEN > InterceptorDeCorrelacion.ORDEN);
        assertTrue(InterceptorDeLimite.ORDEN < InterceptorDeSeguridad.ORDEN);
    }

    /** arrancar levanta solo la configuración de resiliencia con un registro de métricas y el valor indicado */
    private static AnnotationConfigApplicationContext arrancar(String limite) {
        AnnotationConfigApplicationContext contexto = new AnnotationConfigApplicationContext();
        contexto.getEnvironment().getPropertySources().addFirst(new MapPropertySource("prueba",
                Map.of(PROPIEDAD, limite)));
        contexto.registerBean(MeterRegistry.class, SimpleMeterRegistry::new);
        contexto.register(ConfiguracionDeLimite.class);
        contexto.refresh();
        return contexto;
    }
}
