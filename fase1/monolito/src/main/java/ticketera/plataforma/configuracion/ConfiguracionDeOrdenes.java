package ticketera.plataforma.configuracion;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.ordenes.adaptador.catalogo.PreciosEnCatalogo;
import ticketera.ordenes.adaptador.grpc.ServicioDeOrdenes;
import ticketera.ordenes.adaptador.inventario.ReservasEnInventario;
import ticketera.ordenes.adaptador.persistencia.OrdenesJdbc;
import ticketera.ordenes.adaptador.persistencia.OutboxJdbc;
import ticketera.ordenes.adaptador.persistencia.TransaccionesJdbc;
import ticketera.ordenes.aplicacion.ConsultarOrden;
import ticketera.ordenes.aplicacion.CrearOrden;
import ticketera.ordenes.aplicacion.puertos.PreciosDeCatalogo;
import ticketera.ordenes.aplicacion.puertos.PublicadorEventos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.Transacciones;
import ticketera.plataforma.observabilidad.Correlacion;

/**
 * ConfiguracionDeOrdenes ensambla el módulo de Órdenes, aparte de RaizDeComposicion como los demás módulos.
 * Los nombres de los beans llevan "DeOrdenes" o "ParaOrdenes" porque Spring no admite dos beans con el mismo nombre.
 */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeOrdenes {

    /** RELOJ es el reloj de todos los casos de uso de Órdenes, en UTC */
    private static final Clock RELOJ = Clock.systemUTC();

    @Bean
    RepositorioOrdenes repositorioDeOrdenes(JdbcClient jdbc) {
        return new OrdenesJdbc(jdbc);
    }

    /** outboxDeOrdenes escribe OrdenCreada en ordenes.outbox con la correlación en curso */
    @Bean
    PublicadorEventos outboxDeOrdenes(JdbcClient jdbc) {
        return new OutboxJdbc(jdbc, Correlacion::actual);
    }

    @Bean
    Transacciones transaccionesDeOrdenes(PlatformTransactionManager gestor) {
        return new TransaccionesJdbc(gestor);
    }

    /** reservasParaOrdenes consulta a Inventario en el mismo proceso, cada llamada con su propia transacción */
    @Bean
    ReservasDeInventario reservasParaOrdenes(GestionReservas gestionReservas) {
        return new ReservasEnInventario(gestionReservas);
    }

    /** preciosParaOrdenes toma el precio autoritativo de la zona desde Catálogo */
    @Bean
    PreciosDeCatalogo preciosParaOrdenes(ListarEventos listarEventos) {
        return new PreciosEnCatalogo(listarEventos);
    }

    @Bean
    CrearOrden crearOrden(ReservasDeInventario reservas, PreciosDeCatalogo precios, RepositorioOrdenes ordenes,
            PublicadorEventos eventos, Transacciones transacciones) {
        return new CrearOrden(reservas, precios, ordenes, eventos, transacciones, RELOJ);
    }

    @Bean
    ConsultarOrden consultarOrden(RepositorioOrdenes ordenes) {
        return new ConsultarOrden(ordenes);
    }

    /** servicioDeOrdenes crea el servicio gRPC de Órdenes, que el servidor publica por ser un bean */
    @Bean
    ServicioDeOrdenes servicioDeOrdenes(CrearOrden crearOrden, ConsultarOrden consultarOrden) {
        return new ServicioDeOrdenes(crearOrden, consultarOrden);
    }
}
