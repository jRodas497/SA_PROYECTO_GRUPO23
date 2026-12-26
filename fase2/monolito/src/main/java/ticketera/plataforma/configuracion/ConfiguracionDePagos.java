package ticketera.plataforma.configuracion;

import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.pagos.adaptador.persistencia.OutboxJdbc;
import ticketera.pagos.adaptador.persistencia.PagosJdbc;
import ticketera.pagos.adaptador.persistencia.TransaccionesJdbc;
import ticketera.pagos.adaptador.programacion.TareaDePagosTardios;
import ticketera.pagos.aplicacion.AprobarPagosTardios;
import ticketera.pagos.aplicacion.CobrarOrden;
import ticketera.pagos.aplicacion.RevertirPago;
import ticketera.pagos.aplicacion.puertos.PublicadorEventos;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.pagos.dominio.ModoDeCobro;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasW3C;

/**
 * ConfiguracionDePagos ensambla el módulo de Pagos con su pasarela simulada cuando el destino es en-proceso. El modo
 * se elige con ticketera.pagos.modo (variable TICKETERA_PAGOS_MODO): APROBAR, RECHAZAR, RECHAZAR_FONDOS o
 * APROBAR_TARDE.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(CondicionDePagosEnProceso.class)
public class ConfiguracionDePagos {

    /** LOG deja en el arranque el modo de cobro activo, para no confundir un rechazo configurado con una falla */
    private static final Logger LOG = LoggerFactory.getLogger(ConfiguracionDePagos.class);

    /** RELOJ es el reloj de todos los casos de uso de Pagos, en UTC */
    private static final Clock RELOJ = Clock.systemUTC();

    @Bean
    RepositorioPagos repositorioDePagos(JdbcClient jdbc) {
        return new PagosJdbc(jdbc);
    }

    /** outboxDePagos escribe PagoAprobado y PagoRechazado en pagos.outbox con la correlación y la traza en curso */
    @Bean
    PublicadorEventos outboxDePagos(JdbcClient jdbc) {
        return new OutboxJdbc(jdbc, Correlacion::actual, TrazasW3C::traceparentActual);
    }

    @Bean
    Transacciones transaccionesDePagos(PlatformTransactionManager gestor) {
        return new TransaccionesJdbc(gestor);
    }

    /** cobrarOrden usa el modo configurado; el retraso del modo tardío supera los 10 minutos de la reserva */
    @Bean
    CobrarOrden cobrarOrden(RepositorioPagos pagos, PublicadorEventos eventos, Transacciones transacciones,
            @Value("${ticketera.pagos.modo:APROBAR}") ModoDeCobro modo,
            @Value("${ticketera.pagos.retraso-tardio:PT10M30S}") Duration retrasoTardio) {
        LOG.atInfo().addKeyValue("modulo", "pagos").addKeyValue("modo", modo)
                .addKeyValue("retrasoTardio", retrasoTardio).log("Pasarela de pagos simulada");
        return new CobrarOrden(pagos, eventos, transacciones, modo, retrasoTardio, RELOJ);
    }

    @Bean
    AprobarPagosTardios aprobarPagosTardios(RepositorioPagos pagos, PublicadorEventos eventos,
            Transacciones transacciones) {
        return new AprobarPagosTardios(pagos, eventos, transacciones, RELOJ);
    }

    /** revertirPago es el puerto de compensación del orquestador de Órdenes */
    @Bean
    RevertirPago revertirPago(RepositorioPagos pagos, Transacciones transacciones) {
        return new RevertirPago(pagos, transacciones, RELOJ);
    }

    @Bean
    TareaDePagosTardios tareaDePagosTardios(AprobarPagosTardios aprobarPagosTardios) {
        return new TareaDePagosTardios(aprobarPagosTardios);
    }
}
