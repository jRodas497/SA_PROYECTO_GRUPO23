package ticketera.plataforma;

import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import ticketera.plataforma.configuracion.ModoDeMigracion;
import ticketera.plataforma.configuracion.ModoDeSiembra;

/** Aplicacion es la clase principal que arranca el servicio de Inventario con Spring Boot */
@SpringBootApplication
public class Aplicacion {

    /** main recibe los argumentos de la línea de comandos y, según lo que pidan, migra la base, siembra los asientos o arranca el servicio; no admite pedir los dos modos a la vez */
    public static void main(String[] args) {
        if (ModoDeMigracion.pedido(args) && ModoDeSiembra.pedido(args)) {
            LoggerFactory.getLogger(Aplicacion.class).error("Se pide migrar o sembrar, no los dos a la vez");
            System.exit(1);
        }
        if (ModoDeMigracion.pedido(args)) {
            System.exit(ModoDeMigracion.ejecutar(args));
        }
        if (ModoDeSiembra.pedido(args)) {
            System.exit(ModoDeSiembra.ejecutar(args));
        }
        SpringApplication.run(Aplicacion.class, args);
    }
}
