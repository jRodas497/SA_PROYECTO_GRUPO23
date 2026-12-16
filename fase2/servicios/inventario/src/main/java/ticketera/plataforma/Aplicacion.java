package ticketera.plataforma;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Aplicacion es la clase principal que arranca el servicio de Inventario con Spring Boot */
@SpringBootApplication
public class Aplicacion {

    /** main recibe los argumentos de la línea de comandos y arranca el contexto de Spring */
    public static void main(String[] args) {
        SpringApplication.run(Aplicacion.class, args);
    }
}
