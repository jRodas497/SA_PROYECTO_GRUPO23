package ticketera.plataforma.configuracion;

import org.springframework.boot.context.properties.ConfigurationProperties;
import ticketera.plataforma.resiliencia.ParametrosDeResiliencia;

/** PropiedadesDeResiliencia reúne la configuración ticketera.resiliencia de las llamadas a Pagos y a Inventario */
@ConfigurationProperties("ticketera.resiliencia")
public record PropiedadesDeResiliencia(ParametrosDeResiliencia pagos, ParametrosDeResiliencia inventario) {

    /** PropiedadesDeResiliencia rechaza al arrancar un servicio sin su bloque de propiedades */
    public PropiedadesDeResiliencia {
        exigir(pagos, "pagos");
        exigir(inventario, "inventario");
    }

    /** exigir falla con el nombre del bloque que no tiene valores */
    private static void exigir(ParametrosDeResiliencia valor, String bloque) {
        if (valor == null) {
            throw new IllegalArgumentException("Faltan las propiedades ticketera.resiliencia." + bloque);
        }
    }
}
