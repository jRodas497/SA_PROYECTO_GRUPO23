package ticketera.plataforma.configuracion;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** PropiedadesDeInventarioRemoto reúne la configuración ticketera.inventario.grpc del cliente de Inventario */
@ConfigurationProperties("ticketera.inventario.grpc")
public record PropiedadesDeInventarioRemoto(
        String direccion,
        String balanceo,
        Duration plazoConfirmar,
        Duration plazoLiberar,
        Duration plazoObtenerVigente) {

    /** PropiedadesDeInventarioRemoto rechaza al arrancar una dirección o una política de balanceo vacías */
    public PropiedadesDeInventarioRemoto {
        exigir(direccion, "direccion");
        exigir(balanceo, "balanceo");
    }

    /** exigir falla con el nombre de la propiedad que no tiene valor */
    private static void exigir(String valor, String propiedad) {
        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException("Falta la propiedad ticketera.inventario.grpc." + propiedad);
        }
    }
}
