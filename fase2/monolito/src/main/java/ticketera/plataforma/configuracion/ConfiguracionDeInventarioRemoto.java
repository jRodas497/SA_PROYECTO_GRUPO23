package ticketera.plataforma.configuracion;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventarioRemoto;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.plataforma.grpc.CanalDeCliente;

/** ConfiguracionDeInventarioRemoto ensambla el cliente del servicio de Inventario cuando el destino es grpc */
@Configuration(proxyBeanMethods = false)
@Conditional(CondicionDeInventarioPorGrpc.class)
@EnableConfigurationProperties(PropiedadesDeInventarioRemoto.class)
public class ConfiguracionDeInventarioRemoto {

    /** canalDeInventario abre el canal hacia el puerto interno; Spring lo cierra al apagar */
    @Bean
    CanalDeCliente canalDeInventario(PropiedadesDeInventarioRemoto propiedades) {
        return CanalDeCliente.hacia(propiedades.direccion(), propiedades.balanceo());
    }

    /** reservasParaOrdenes llama a Inventario por la red, con el plazo de cada operación */
    @Bean
    ReservasDeInventario reservasParaOrdenes(@Qualifier("canalDeInventario") CanalDeCliente canal,
            PropiedadesDeInventarioRemoto propiedades) {
        return new ReservasEnInventarioRemoto(canal.canal(), new ReservasEnInventarioRemoto.Plazos(
                propiedades.plazoConfirmar(), propiedades.plazoLiberar(), propiedades.plazoObtenerVigente()));
    }
}
