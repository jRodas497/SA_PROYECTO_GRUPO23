package ticketera.plataforma.configuracion;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.notificaciones.aplicacion.ConsultarBoleto;
import ticketera.notificaciones.aplicacion.EmitirBoleto;
import ticketera.ordenes.adaptador.catalogo.PreciosEnCatalogo;
import ticketera.ordenes.adaptador.grpc.ServicioDeOrdenes;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventario;
import ticketera.ordenes.adaptador.kafka.ConsumidorDeLaSaga;
import ticketera.ordenes.adaptador.kafka.EventosDeLaSaga;
import ticketera.ordenes.adaptador.notificaciones.BoletosEnNotificaciones;
import ticketera.ordenes.adaptador.pagos.CobrosEnPagos;
import ticketera.ordenes.adaptador.persistencia.OrdenesJdbc;
import ticketera.ordenes.adaptador.persistencia.OutboxJdbc;
import ticketera.ordenes.adaptador.persistencia.TransaccionesJdbc;
import ticketera.ordenes.adaptador.programacion.TareasDeLaSaga;
import ticketera.ordenes.aplicacion.ConsultarOrden;
import ticketera.ordenes.aplicacion.CrearOrden;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.puertos.PreciosDeCatalogo;
import ticketera.ordenes.aplicacion.puertos.PublicadorEventos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.Transacciones;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.pagos.aplicacion.CobrarOrden;
import ticketera.pagos.aplicacion.RevertirPago;
import ticketera.plataforma.idempotencia.ConsumidorIdempotente;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasW3C;
import ticketera.plataforma.outbox.PropiedadesDeEventos;

/**
 * ConfiguracionDeOrdenes ensambla el módulo de Órdenes y su Saga orquestada, aparte de RaizDeComposicion como los
 * demás módulos. Los nombres de los beans llevan "DeOrdenes" o "ParaOrdenes" porque Spring no admite dos beans con
 * el mismo nombre.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PropiedadesDelConsumidorDeLaSaga.class)
public class ConfiguracionDeOrdenes {

    /** RELOJ es el reloj de todos los casos de uso de Órdenes, en UTC */
    private static final Clock RELOJ = Clock.systemUTC();

    /** repositorioDeOrdenes guarda la correlación en curso en cada orden y en cada paso, y la traza con la orden */
    @Bean
    RepositorioOrdenes repositorioDeOrdenes(JdbcClient jdbc) {
        return new OrdenesJdbc(jdbc, Correlacion::actual, TrazasW3C::traceparentActual);
    }

    /** outboxDeOrdenes escribe OrdenCreada en ordenes.outbox con la correlación y la traza en curso */
    @Bean
    PublicadorEventos outboxDeOrdenes(JdbcClient jdbc) {
        return new OutboxJdbc(jdbc, Correlacion::actual, TrazasW3C::traceparentActual);
    }

    @Bean
    Transacciones transaccionesDeOrdenes(PlatformTransactionManager gestor) {
        return new TransaccionesJdbc(gestor);
    }

    /** reservasParaOrdenes llama a Inventario en el mismo proceso, cada llamada con su propia transacción */
    @Bean
    @Conditional(CondicionDeInventarioEnProceso.class)
    ReservasDeInventario reservasParaOrdenes(GestionReservas gestionReservas) {
        return new ReservasEnInventario(gestionReservas);
    }

    /** preciosParaOrdenes toma el precio autoritativo de la zona desde Catálogo */
    @Bean
    PreciosDeCatalogo preciosParaOrdenes(ListarEventos listarEventos) {
        return new PreciosEnCatalogo(listarEventos);
    }

    /** cobrosParaOrdenes pide y revierte cobros en Pagos, en el mismo proceso */
    @Bean
    @Conditional(CondicionDePagosEnProceso.class)
    CobrosDePagos cobrosParaOrdenes(CobrarOrden cobrarOrden, RevertirPago revertirPago) {
        return new CobrosEnPagos(cobrarOrden, revertirPago);
    }

    /** boletosParaOrdenes emite y consulta boletos en Notificaciones, en el mismo proceso */
    @Bean
    BoletosDeNotificaciones boletosParaOrdenes(EmitirBoleto emitirBoleto, ConsultarBoleto consultarBoleto) {
        return new BoletosEnNotificaciones(emitirBoleto, consultarBoleto);
    }

    @Bean
    CrearOrden crearOrden(ReservasDeInventario reservas, PreciosDeCatalogo precios, RepositorioOrdenes ordenes,
            PublicadorEventos eventos, Transacciones transacciones) {
        return new CrearOrden(reservas, precios, ordenes, eventos, transacciones, RELOJ);
    }

    @Bean
    ConsultarOrden consultarOrden(RepositorioOrdenes ordenes, BoletosDeNotificaciones boletos) {
        return new ConsultarOrden(ordenes, boletos);
    }

    /** orquestadorDeCompra es la Saga: el único que decide el paso siguiente de una compra */
    @Bean
    OrquestadorDeCompra orquestadorDeCompra(RepositorioOrdenes ordenes, ReservasDeInventario reservas,
            CobrosDePagos cobros, BoletosDeNotificaciones boletos) {
        return new OrquestadorDeCompra(ordenes, reservas, cobros, boletos, RELOJ);
    }

    /** tareasDeLaSaga pide los cobros nuevos y retoma las órdenes detenidas; las ejecuta el @EnableScheduling */
    @Bean
    TareasDeLaSaga tareasDeLaSaga(OrquestadorDeCompra saga,
            @Value("${ticketera.ordenes.saga.detenida-tras:PT30S}") Duration detenidaTras,
            OpenTelemetry openTelemetry) {
        return new TareasDeLaSaga(saga, detenidaTras, openTelemetry);
    }

    /**
     * consumidorDeLaSaga escucha pago-aprobado, pago-rechazado y reserva-expirada mientras vive la aplicación y abre un
     * span por cada evento
     */
    @Bean(initMethod = "iniciar", destroyMethod = "detener")
    ConsumidorDeLaSaga consumidorDeLaSaga(PropiedadesDeEventos propiedades, PropiedadesDelConsumidorDeLaSaga consumidor,
            MeterRegistry registro, OrquestadorDeCompra saga, ConsumidorIdempotente idempotente,
            OpenTelemetry openTelemetry) {
        EventosDeLaSaga eventos = EventosDeLaSaga.de(saga);
        return ConsumidorDeLaSaga.conectadoA(propiedades, consumidor, registro,
                (topico, valor) -> eventos.atender(topico, valor).map(EstadoOrden::name).orElse("SIN_ORDEN"),
                idempotente::procesar, openTelemetry);
    }

    /** servicioDeOrdenes crea el servicio gRPC de Órdenes, que el servidor publica por ser un bean */
    @Bean
    ServicioDeOrdenes servicioDeOrdenes(CrearOrden crearOrden, ConsultarOrden consultarOrden) {
        return new ServicioDeOrdenes(crearOrden, consultarOrden);
    }
}
