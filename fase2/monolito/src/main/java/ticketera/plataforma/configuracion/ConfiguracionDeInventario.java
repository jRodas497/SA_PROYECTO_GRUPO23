package ticketera.plataforma.configuracion;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.catalogo.aplicacion.ListarAsientosDeEvento;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.inventario.adaptador.grpc.ServicioDeInventario;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.OutboxJdbc;
import ticketera.inventario.adaptador.persistencia.ReservasJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.adaptador.programacion.TareaDeExpiracion;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.ExpirarReservas;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.plataforma.observabilidad.AsientosConMetricas;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasW3C;

/**
 * ConfiguracionDeInventario ensambla el módulo de Inventario; está aparte de RaizDeComposicion para no chocar con
 * otros módulos. Los nombres de los beans llevan "DeInventario" porque Spring no admite dos beans con el mismo nombre.
 * Solo se carga con el destino en-proceso
 */
@Configuration(proxyBeanMethods = false)
@Conditional(CondicionDeInventarioEnProceso.class)
public class ConfiguracionDeInventario {

    /** RELOJ es el reloj de todos los casos de uso de Inventario, en UTC */
    private static final Clock RELOJ = Clock.systemUTC();

    /** asientosDeInventario crea la persistencia de los asientos, que además cuenta los que se venden */
    @Bean
    RepositorioAsientos asientosDeInventario(JdbcClient jdbc, MeterRegistry registro) {
        return new AsientosConMetricas(new AsientosJdbc(jdbc), registro);
    }

    @Bean
    RepositorioReservas reservasDeInventario(JdbcClient jdbc) {
        return new ReservasJdbc(jdbc);
    }

    /** outboxDeInventario escribe ReservaCreada y ReservaExpirada en inventario.outbox con la correlación y la traza en curso */
    @Bean
    PublicadorEventos outboxDeInventario(JdbcClient jdbc) {
        return new OutboxJdbc(jdbc, Correlacion::actual, TrazasW3C::traceparentActual);
    }

    @Bean
    Transacciones transaccionesDeInventario(PlatformTransactionManager gestor) {
        return new TransaccionesJdbc(gestor);
    }

    @Bean
    ReservarAsiento reservarAsiento(RepositorioAsientos asientos, RepositorioReservas reservas,
            PublicadorEventos eventos, Transacciones transacciones) {
        return new ReservarAsiento(asientos, reservas, eventos, transacciones, RELOJ);
    }

    @Bean
    ConsultarDisponibilidad consultarDisponibilidad(RepositorioAsientos asientos) {
        return new ConsultarDisponibilidad(asientos);
    }

    @Bean
    ExpirarReservas expirarReservas(RepositorioAsientos asientos, RepositorioReservas reservas,
            PublicadorEventos eventos, Transacciones transacciones) {
        return new ExpirarReservas(asientos, reservas, eventos, transacciones, RELOJ);
    }

    /** gestionReservas es el puerto del orquestador de Órdenes: obtener la reserva vigente, confirmarla o liberarla */
    @Bean
    GestionReservas gestionReservas(RepositorioAsientos asientos, RepositorioReservas reservas,
            Transacciones transacciones) {
        return new GestionReservas(asientos, reservas, transacciones, RELOJ);
    }

    /** inicializarAsientos es el puerto con el que la semilla de datos crea los asientos de cada evento */
    @Bean
    InicializarAsientos inicializarAsientos(RepositorioAsientos asientos, Transacciones transacciones) {
        return new InicializarAsientos(asientos, transacciones);
    }

    /**
     * semillaDeInventario copia en cada arranque los asientos de Catálogo al inventario, de modo que
     * {@code docker compose up} deja el sistema listo para vender. Se apaga con ticketera.inventario.semilla.habilitada.
     */
    @Bean
    @ConditionalOnProperty(name = "ticketera.inventario.semilla.habilitada", havingValue = "true", matchIfMissing = true)
    SemillaDeInventario semillaDeInventario(ListarEventos listarEventos, ListarAsientosDeEvento listarAsientos,
            InicializarAsientos inicializarAsientos) {
        return new SemillaDeInventario(listarEventos, listarAsientos, inicializarAsientos);
    }

    /** servicioDeInventario crea el servicio gRPC de Inventario, que el servidor publica por ser un bean */
    @Bean
    ServicioDeInventario servicioDeInventario(ConsultarDisponibilidad consultar, ReservarAsiento reservar) {
        return new ServicioDeInventario(consultar, reservar);
    }

    /** tareaDeExpiracion devuelve al inventario los asientos de las reservas vencidas, cada 15 s por defecto */
    @Bean
    TareaDeExpiracion tareaDeExpiracion(ExpirarReservas expirarReservas) {
        return new TareaDeExpiracion(expirarReservas);
    }
}
