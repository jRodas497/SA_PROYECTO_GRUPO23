package ticketera.plataforma;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import ticketera.plataforma.configuracion.ModoDeMigracion;

/** Aplicacion es la clase principal que arranca el servicio de Inventario con Spring Boot */
@SpringBootApplication
public class Aplicacion {

    /** main recibe los argumentos de la línea de comandos y, según lo que pidan, migra la base o arranca el servicio */
    public static void main(String[] args) {
        if (ModoDeMigracion.pedido(args)) {
            System.exit(ModoDeMigracion.ejecutar(args));
        }
        SpringApplication.run(Aplicacion.class, args);
    }
}
