package ticketera.plataforma.configuracion;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** PropiedadesDePagosRemoto reúne la configuración ticketera.pagos.grpc del cliente de Pagos */
@ConfigurationProperties("ticketera.pagos.grpc")
public record PropiedadesDePagosRemoto(
        String direccion,
        String balanceo,
        Duration plazoCobrar,
        Duration plazoRevertir,
        Duration plazoConsultar) {

    /** PropiedadesDePagosRemoto rechaza al arrancar una dirección o una política de balanceo vacías */
    public PropiedadesDePagosRemoto {
        exigir(direccion, "direccion");
        exigir(balanceo, "balanceo");
    }

    /** exigir falla con el nombre de la propiedad que no tiene valor */
    private static void exigir(String valor, String propiedad) {
        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException("Falta la propiedad ticketera.pagos.grpc." + propiedad);
        }
    }
}
