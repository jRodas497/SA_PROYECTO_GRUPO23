package ticketera.plataforma.configuracion;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.notificaciones.adaptador.persistencia.BoletosJdbc;
import ticketera.notificaciones.adaptador.persistencia.OutboxJdbc;
import ticketera.notificaciones.adaptador.persistencia.TransaccionesJdbc;
import ticketera.notificaciones.adaptador.qr.GeneradorQrZxing;
import ticketera.notificaciones.aplicacion.ConsultarBoleto;
import ticketera.notificaciones.aplicacion.EmitirBoleto;
import ticketera.notificaciones.aplicacion.puertos.RepositorioBoletos;
import ticketera.plataforma.observabilidad.Correlacion;

/** ConfiguracionDeNotificaciones ensambla el módulo de Notificaciones; está aparte de RaizDeComposicion para no chocar con otros módulos */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeNotificaciones {

    @Bean
    RepositorioBoletos repositorioBoletos(JdbcClient jdbc) {
        return new BoletosJdbc(jdbc);
    }

    /** emitirBoleto es el puerto que el orquestador de Órdenes llama cuando la compra queda confirmada */
    @Bean
    EmitirBoleto emitirBoleto(RepositorioBoletos boletos, JdbcClient jdbc, PlatformTransactionManager gestor) {
        return new EmitirBoleto(boletos, new OutboxJdbc(jdbc, Correlacion::actual), new GeneradorQrZxing(),
                new TransaccionesJdbc(gestor), Clock.systemUTC());
    }

    @Bean
    ConsultarBoleto consultarBoleto(RepositorioBoletos boletos) {
        return new ConsultarBoleto(boletos);
    }
}
