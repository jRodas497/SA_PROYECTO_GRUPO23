package ticketera.plataforma.configuracion;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import ticketera.ordenes.adaptador.pagos.CobrosEnPagosRemoto;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.plataforma.grpc.CanalDeCliente;

/** ConfiguracionDePagosRemoto ensambla el cliente del servicio de Pagos cuando el destino es grpc */
@Configuration(proxyBeanMethods = false)
@Conditional(CondicionDePagosPorGrpc.class)
@EnableConfigurationProperties(PropiedadesDePagosRemoto.class)
public class ConfiguracionDePagosRemoto {

    /** canalDePagos abre el canal hacia el servicio de Pagos; Spring lo cierra al apagar */
    @Bean
    CanalDeCliente canalDePagos(PropiedadesDePagosRemoto propiedades) {
        return CanalDeCliente.hacia(propiedades.direccion(), propiedades.balanceo());
    }

    /** cobrosParaOrdenes pide, consulta y revierte cobros en Pagos por la red, con el plazo de cada operación */
    @Bean
    CobrosDePagos cobrosParaOrdenes(@Qualifier("canalDePagos") CanalDeCliente canal,
            PropiedadesDePagosRemoto propiedades) {
        return new CobrosEnPagosRemoto(canal.canal(), new CobrosEnPagosRemoto.Plazos(
                propiedades.plazoCobrar(), propiedades.plazoRevertir(), propiedades.plazoConsultar()));
    }
}
