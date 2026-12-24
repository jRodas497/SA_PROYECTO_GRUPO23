package ticketera.plataforma.configuracion;

import io.opentelemetry.api.OpenTelemetry;
import java.time.Clock;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.plataforma.eventos.ConversorDeEventos;
import ticketera.plataforma.eventos.EsquemasDeEventos;
import ticketera.plataforma.outbox.PendientesJdbc;
import ticketera.plataforma.outbox.ProductorKafkaAvro;
import ticketera.plataforma.outbox.PropiedadesDeEventos;
import ticketera.plataforma.outbox.PublicadorDeOutbox;

/** ConfiguracionDeEventos ensambla el publicador único de las tablas outbox */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PropiedadesDeEventos.class)
public class ConfiguracionDeEventos {

    /**
     * publicadorDeOutbox crea el publicador con el SDK de trazas, lo arranca con la aplicación y lo detiene antes de
     * cerrar la base
     */
    @Bean(initMethod = "iniciar", destroyMethod = "detener")
    PublicadorDeOutbox publicadorDeOutbox(JdbcClient jdbc, PlatformTransactionManager gestor,
            PropiedadesDeEventos propiedades, Environment entorno, OpenTelemetry openTelemetry) {
        PendientesJdbc pendientes = new PendientesJdbc(jdbc, gestor,
                modulosDelRelay(DestinoDeInventario.de(entorno), DestinoDePagos.de(entorno)),
                propiedades.refrescoTablas(), Clock.systemUTC());
        return new PublicadorDeOutbox(pendientes, new ConversorDeEventos(new EsquemasDeEventos()),
                ProductorKafkaAvro.conectadoA(propiedades), propiedades, openTelemetry);
    }

    /** modulosDelRelay devuelve los módulos cuya outbox publica el monolito; con grpc, la de ese módulo es ajena */
    static List<String> modulosDelRelay(DestinoDeInventario inventario, DestinoDePagos pagos) {
        return ModulosDePersistencia.de(inventario, pagos);
    }
}
