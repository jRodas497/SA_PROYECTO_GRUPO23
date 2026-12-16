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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.aplicacion.DistribucionDeEventos;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;

/** ModoDeSiembra es la ejecución aparte que solo crea los asientos que faltan y termina; va sin @Configuration para que el arranque normal no la recoja */
@ImportAutoConfiguration(DataSourceAutoConfiguration.class)
@Import(ConfiguracionDeBaseDeDatos.class)
public class ModoDeSiembra {

    /** ARGUMENTO es el argumento de la línea de comandos que pide este modo */
    public static final String ARGUMENTO = "sembrar";

    /** LOG registra cuántos asientos nuevos quedaron por evento y las fallas */
    private static final Logger LOG = LoggerFactory.getLogger(ModoDeSiembra.class);

    /** pedido indica si los argumentos piden sembrar en lugar de arrancar el servicio */
    public static boolean pedido(String[] argumentos) {
        return List.of(argumentos).contains(ARGUMENTO);
    }

    /** ejecutar siembra los eventos sobre las tablas ya migradas y devuelve el código de salida del proceso: 0 si terminó bien y 1 si falló */
    public static int ejecutar(String[] argumentos) {
        try (ConfigurableApplicationContext contexto = contexto(argumentos)) {
            sembrar(contexto.getBean(DataSource.class));
            LOG.info("Siembra terminada");
            return 0;
        } catch (RuntimeException falla) {
            LOG.error("Falló la siembra", falla);
            return 1;
        }
    }

    /** contexto arranca lo mínimo para llegar a la base: la configuración y la fuente de datos */
    static ConfigurableApplicationContext contexto(String[] argumentos) {
        return new SpringApplicationBuilder(ModoDeSiembra.class)
                .web(WebApplicationType.NONE)
                .run(argumentos);
    }

    /** sembrar recorre los eventos, cada uno en su transacción, e inserta solo los asientos que no existen */
    private static void sembrar(DataSource baseDeDatos) {
        InicializarAsientos inicializar = new InicializarAsientos(
                new AsientosJdbc(JdbcClient.create(baseDeDatos)),
                new TransaccionesJdbc(new DataSourceTransactionManager(baseDeDatos)));
        for (DistribucionDeEventos.Evento evento : DistribucionDeEventos.EVENTOS) {
            List<DatosAsiento> asientos = evento.asientos();
            int nuevos = inicializar.ejecutar(evento.eventoId(), asientos);
            LOG.atInfo().addKeyValue("modulo", "inventario").addKeyValue("operacion", "sembrarAsientos")
                    .addKeyValue("eventoId", evento.eventoId()).addKeyValue("asientos", asientos.size())
                    .addKeyValue("nuevos", nuevos).addKeyValue("resultado", "OK")
                    .log("Asientos del evento sembrados en el inventario");
        }
    }
}
