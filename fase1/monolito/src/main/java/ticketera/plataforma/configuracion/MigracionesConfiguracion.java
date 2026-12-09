package ticketera.plataforma.configuracion;

import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** MigracionesConfiguracion registra el proceso que migra los esquemas apenas se crea la fuente de datos */
@Configuration(proxyBeanMethods = false)
public class MigracionesConfiguracion {

    /** migrarAlCrearLaBase crea el procesador que migra antes de entregar la fuente de datos a cualquier otro bean */
    @Bean
    static BeanPostProcessor migrarAlCrearLaBase() {
        return new MigradorDeFuenteDeDatos(new MigracionesPorModulo(ModulosDePersistencia.NOMBRES));
    }

    /** MigradorDeFuenteDeDatos ejecuta las migraciones una sola vez con la primera fuente de datos que se crea */
    private static final class MigradorDeFuenteDeDatos implements BeanPostProcessor {

        private final MigracionesPorModulo migraciones;
        private final AtomicBoolean ejecutado = new AtomicBoolean(false);

        /** MigradorDeFuenteDeDatos recibe las migraciones que debe ejecutar */
        MigradorDeFuenteDeDatos(MigracionesPorModulo migraciones) {
            this.migraciones = migraciones;
        }

        /** postProcessAfterInitialization migra los esquemas si el bean es una fuente de datos y lo devuelve sin cambios */
        @Override
        public Object postProcessAfterInitialization(Object bean, String nombre) {
            if (bean instanceof DataSource baseDeDatos && ejecutado.compareAndSet(false, true)) {
                migraciones.migrar(baseDeDatos);
            }
            return bean;
        }
    }
}
