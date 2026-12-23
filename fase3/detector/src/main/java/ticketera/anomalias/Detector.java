package ticketera.anomalias;

import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;
import ticketera.anomalias.calibracion.Herramientas;

/**
 * Sin argumentos es el servicio que vigila Prometheus. Con {@code capturar} o {@code calibrar} hace ese trabajo y termina:
 * la imagen del detector sirve también para calibrar, con el mismo código que después puntúa.
 */
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class Detector {

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && Herramientas.ORDENES.contains(args[0])) {
            Herramientas.ejecutar(args[0], Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        SpringApplication.run(Detector.class, args);
    }
}
