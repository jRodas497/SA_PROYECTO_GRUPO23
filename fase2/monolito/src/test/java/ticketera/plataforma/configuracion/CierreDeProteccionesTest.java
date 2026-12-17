package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;

/**
 * CierreDeProteccionesTest arma solo las configuraciones de resiliencia y de los dos clientes remotos, sin base de
 * datos, y comprueba que Spring cierra las protecciones al apagar el contexto
 */
class CierreDeProteccionesTest {

    /** alApagarElContextoSeCierranLasProteccionesDeLosDosServicios verifica el método de cierre de cada bean */
    @Test
    void alApagarElContextoSeCierranLasProteccionesDeLosDosServicios() throws IOException {
        AnnotationConfigApplicationContext contexto = contexto();
        ProteccionDeLlamadas pagos = contexto.getBean("proteccionDePagos", ProteccionDeLlamadas.class);
        ProteccionDeLlamadas inventario = contexto.getBean("proteccionDeInventario", ProteccionDeLlamadas.class);
        abrir(pagos);
        abrir(inventario);
        assertEquals(CircuitBreaker.State.OPEN, pagos.estadoDelCircuito());
        assertEquals(CircuitBreaker.State.OPEN, inventario.estadoDelCircuito());

        contexto.close();

        assertEquals(CircuitBreaker.State.CLOSED, pagos.estadoDelCircuito(), "pagos se cerró al apagar");
        assertEquals(CircuitBreaker.State.CLOSED, inventario.estadoDelCircuito(), "inventario se cerró al apagar");
    }

    /** contexto arranca las tres configuraciones con el application.yml real y circuitos que abren con dos fallas */
    private static AnnotationConfigApplicationContext contexto() throws IOException {
        AnnotationConfigApplicationContext contexto = new AnnotationConfigApplicationContext();
        contexto.getEnvironment().getPropertySources().addFirst(new MapPropertySource("prueba", Map.of(
                "ticketera.pagos.destino", "grpc",
                "ticketera.inventario.destino", "grpc",
                "ticketera.resiliencia.pagos.intentos-maximos", "1",
                "ticketera.resiliencia.pagos.ventana", "2",
                "ticketera.resiliencia.pagos.minimo-llamadas", "2",
                "ticketera.resiliencia.inventario.intentos-maximos", "1",
                "ticketera.resiliencia.inventario.ventana", "2",
                "ticketera.resiliencia.inventario.minimo-llamadas", "2")));
        for (PropertySource<?> fuente : new YamlPropertySourceLoader()
                .load("monolito", new ClassPathResource("application.yml"))) {
            contexto.getEnvironment().getPropertySources().addLast(fuente);
        }
        contexto.register(ConfiguracionDeResiliencia.class, ConfiguracionDePagosRemoto.class,
                ConfiguracionDeInventarioRemoto.class);
        contexto.refresh();
        return contexto;
    }

    /** abrir provoca dos fallas seguidas, que bastan para abrir el circuito de la prueba */
    private static void abrir(ProteccionDeLlamadas proteccion) {
        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalArgumentException.class, () -> proteccion.ejecutar("Operacion", () -> {
                throw new IllegalArgumentException("falló");
            }));
        }
    }
}
