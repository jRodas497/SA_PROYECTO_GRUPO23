package ticketera.plataforma.configuracion;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.notificaciones.adaptador.grpc.ServicioDeBoletos;
import ticketera.notificaciones.adaptador.persistencia.BoletosJdbc;
import ticketera.notificaciones.adaptador.persistencia.OutboxJdbc;
import ticketera.notificaciones.adaptador.persistencia.TransaccionesJdbc;
import ticketera.notificaciones.adaptador.qr.GeneradorQrZxing;
import ticketera.notificaciones.aplicacion.ConsultarBoleto;
import ticketera.notificaciones.aplicacion.EmitirBoleto;
import ticketera.notificaciones.aplicacion.ValidarBoleto;
import ticketera.notificaciones.aplicacion.puertos.RepositorioBoletos;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasW3C;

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
        return new EmitirBoleto(boletos, new OutboxJdbc(jdbc, Correlacion::actual, TrazasW3C::traceparentActual), new GeneradorQrZxing(),
                new TransaccionesJdbc(gestor), Clock.systemUTC());
    }

    @Bean
    ConsultarBoleto consultarBoleto(RepositorioBoletos boletos) {
        return new ConsultarBoleto(boletos);
    }

    /** validarBoleto es el caso de uso de la entrada del evento */
    @Bean
    ValidarBoleto validarBoleto(JdbcClient jdbc) {
        return new ValidarBoleto(new BoletosJdbc(jdbc), Clock.systemUTC());
    }

    /** servicioDeBoletos crea el servicio gRPC de la entrada, que el servidor publica por ser un bean */
    @Bean
    ServicioDeBoletos servicioDeBoletos(ValidarBoleto validarBoleto, MeterRegistry registro) {
        return new ServicioDeBoletos(validarBoleto, registro);
    }
}
