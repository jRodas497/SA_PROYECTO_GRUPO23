package ticketera.plataforma.configuracion;

import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.grpc.Channel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import ticketera.ordenes.adaptador.inventario.InventarioSinRespuesta;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventarioConResiliencia;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventarioRemoto;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.plataforma.grpc.CanalDeCliente;
import ticketera.plataforma.observabilidad.InterceptorDeTrazasCliente;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;

/** ConfiguracionDeInventarioRemoto ensambla el cliente del servicio de Inventario cuando el destino es grpc */
@Configuration(proxyBeanMethods = false)
@Conditional(CondicionDeInventarioPorGrpc.class)
@EnableConfigurationProperties({PropiedadesDeInventarioRemoto.class, PropiedadesDeResiliencia.class})
public class ConfiguracionDeInventarioRemoto {

    /** canalDeInventario abre el canal hacia el puerto interno; Spring lo cierra al apagar */
    @Bean
    CanalDeCliente canalDeInventario(PropiedadesDeInventarioRemoto propiedades) {
        return CanalDeCliente.hacia(propiedades.direccion(), propiedades.balanceo());
    }

    /** proteccionDeInventario arma los reintentos, el bulkhead y el circuit breaker de Inventario; Spring la cierra */
    @Bean(destroyMethod = "cerrar")
    ProteccionDeLlamadas proteccionDeInventario(PropiedadesDeResiliencia propiedades, CircuitBreakerRegistry circuitos,
            BulkheadRegistry bulkheads, RetryRegistry reintentos) {
        return new ProteccionDeLlamadas("inventario", propiedades.inventario(), circuitos, bulkheads, reintentos,
                ReservasEnInventarioConResiliencia::esResultadoDeNegocio,
                ReservasEnInventarioConResiliencia::esReintentable, InventarioSinRespuesta::new);
    }

    /** reservasParaOrdenes llama a Inventario por la red, con el plazo de cada operación, trazas y bajo la protección */
    @Bean
    ReservasDeInventario reservasParaOrdenes(@Qualifier("canalDeInventario") CanalDeCliente canal,
            PropiedadesDeInventarioRemoto propiedades,
            @Qualifier("proteccionDeInventario") ProteccionDeLlamadas proteccion,
            ObjectProvider<InterceptorDeTrazasCliente> trazas) {
        Channel conTrazas = trazas.getIfAvailable(InterceptorDeTrazasCliente::sinExportar).sobre(canal.canal());
        return new ReservasEnInventarioConResiliencia(
                new ReservasEnInventarioRemoto(conTrazas, new ReservasEnInventarioRemoto.Plazos(
                        propiedades.plazoConfirmar(), propiedades.plazoLiberar(), propiedades.plazoObtenerVigente())),
                proteccion);
    }
}
