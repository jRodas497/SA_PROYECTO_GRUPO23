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
import ticketera.ordenes.adaptador.pagos.CobrosEnPagosConResiliencia;
import ticketera.ordenes.adaptador.pagos.CobrosEnPagosRemoto;
import ticketera.ordenes.adaptador.pagos.PagosSinRespuesta;
import ticketera.ordenes.adaptador.pagos.ReversionSinPago;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.plataforma.grpc.CanalDeCliente;
import ticketera.plataforma.observabilidad.InterceptorDeTrazasCliente;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;

/** ConfiguracionDePagosRemoto ensambla el cliente del servicio de Pagos cuando el destino es grpc */
@Configuration(proxyBeanMethods = false)
@Conditional(CondicionDePagosPorGrpc.class)
@EnableConfigurationProperties({PropiedadesDePagosRemoto.class, PropiedadesDeResiliencia.class})
public class ConfiguracionDePagosRemoto {

    /** canalDePagos abre el canal hacia el servicio de Pagos; Spring lo cierra al apagar */
    @Bean
    CanalDeCliente canalDePagos(PropiedadesDePagosRemoto propiedades) {
        return CanalDeCliente.hacia(propiedades.direccion(), propiedades.balanceo());
    }

    /** proteccionDePagos arma los reintentos, el bulkhead y el circuit breaker de Pagos; Spring la cierra al apagar */
    @Bean(destroyMethod = "cerrar")
    ProteccionDeLlamadas proteccionDePagos(PropiedadesDeResiliencia propiedades, CircuitBreakerRegistry circuitos,
            BulkheadRegistry bulkheads, RetryRegistry reintentos) {
        return new ProteccionDeLlamadas("pagos", propiedades.pagos(), circuitos, bulkheads, reintentos,
                ReversionSinPago.class::isInstance, CobrosEnPagosConResiliencia::esReintentable,
                PagosSinRespuesta::new);
    }

    /** cobrosParaOrdenes pide, consulta y revierte cobros en Pagos por la red, con plazos, trazas y bajo la protección */
    @Bean
    CobrosDePagos cobrosParaOrdenes(@Qualifier("canalDePagos") CanalDeCliente canal,
            PropiedadesDePagosRemoto propiedades, @Qualifier("proteccionDePagos") ProteccionDeLlamadas proteccion,
            ObjectProvider<InterceptorDeTrazasCliente> trazas) {
        Channel conTrazas = trazas.getIfAvailable(InterceptorDeTrazasCliente::sinExportar).sobre(canal.canal());
        return new CobrosEnPagosConResiliencia(new CobrosEnPagosRemoto(conTrazas,
                new CobrosEnPagosRemoto.Plazos(
                        propiedades.plazoCobrar(), propiedades.plazoRevertir(), propiedades.plazoConsultar())),
                proteccion);
    }
}
