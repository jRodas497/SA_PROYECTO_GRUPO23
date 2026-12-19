package ticketera.plataforma.configuracion;

import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;

/** ModoDeMigracion es la ejecución aparte que solo corre Flyway y termina; va sin @Configuration para que el arranque normal no la recoja */
@ImportAutoConfiguration(DataSourceAutoConfiguration.class)
@Import(ConfiguracionDeBaseDeDatos.class)
public class ModoDeMigracion {

    /** ARGUMENTO es el argumento de la línea de comandos que pide este modo */
    public static final String ARGUMENTO = "migrar";

    /** LOG registra el resultado de la migración */
    private static final Logger LOG = LoggerFactory.getLogger(ModoDeMigracion.class);

    /** pedido indica si los argumentos piden migrar en lugar de arrancar el servicio */
    public static boolean pedido(String[] argumentos) {
        return List.of(argumentos).contains(ARGUMENTO);
    }

    /** ejecutar migra los esquemas del servicio y devuelve el código de salida del proceso: 0 si terminó bien y 1 si falló */
    public static int ejecutar(String[] argumentos) {
        try (ConfigurableApplicationContext contexto = contexto(argumentos)) {
            new MigracionesPorModulo(ModulosDePersistencia.NOMBRES).migrar(contexto.getBean(DataSource.class));
            LOG.info("Migración terminada");
            return 0;
        } catch (RuntimeException falla) {
            LOG.error("Falló la migración", falla);
            return 1;
        }
    }

    /** contexto arranca lo mínimo para llegar a la base: la configuración y la fuente de datos */
    static ConfigurableApplicationContext contexto(String[] argumentos) {
        return new SpringApplicationBuilder(ModoDeMigracion.class)
                .web(WebApplicationType.NONE)
                .run(argumentos);
    }
}
