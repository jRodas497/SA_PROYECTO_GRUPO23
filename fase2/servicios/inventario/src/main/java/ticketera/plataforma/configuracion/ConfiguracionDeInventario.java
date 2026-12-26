package ticketera.plataforma.configuracion;

import io.grpc.BindableService;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import ticketera.inventario.adaptador.grpc.ServicioDeInventario;
import ticketera.inventario.adaptador.grpc.ServicioDeInventarioInterno;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.ConteoDeAsientosJdbc;
import ticketera.inventario.adaptador.persistencia.OutboxJdbc;
import ticketera.inventario.adaptador.persistencia.ReservasJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.adaptador.programacion.TareaDeExpiracion;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.ExpirarReservas;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.aplicacion.puertos.ConteoDeAsientos;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.observabilidad.AsientosConMetricas;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasW3C;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacion;
import ticketera.plataforma.observabilidad.InterceptorDeMetricas;
import ticketera.plataforma.observabilidad.InterceptorDeTrazas;
import ticketera.plataforma.observabilidad.MetricasDeAsientos;
import ticketera.plataforma.resiliencia.InterceptorDeLimite;

/** ConfiguracionDeInventario ensambla los casos de uso de Inventario con su persistencia en PostgreSQL */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class ConfiguracionDeInventario {

    /** RELOJ es el reloj de todos los casos de uso de Inventario, en UTC */
    private static final Clock RELOJ = Clock.systemUTC();

    /** NOMBRE_LIMITE_INTERNO es el valor de la etiqueta name en las métricas del límite del puerto interno */
    static final String NOMBRE_LIMITE_INTERNO = "inventario-interno";

    /** asientosDeInventario crea la persistencia de los asientos, que además cuenta los que se venden */
    @Bean
    RepositorioAsientos asientosDeInventario(JdbcClient jdbc, MeterRegistry registro) {
        return new AsientosConMetricas(new AsientosJdbc(jdbc), registro);
    }

    /** conteoDeAsientos crea la lectura agrupada de asientos disponibles y reservados por evento */
    @Bean
    ConteoDeAsientos conteoDeAsientos(JdbcClient jdbc) {
        return new ConteoDeAsientosJdbc(jdbc);
    }

    /** metricasDeAsientos publica los asientos disponibles y reservados por evento con una caché de vigencia corta */
    @Bean
    MetricasDeAsientos metricasDeAsientos(ConteoDeAsientos conteo, MeterRegistry registro,
            @Value("${ticketera.inventario.metricas.asientos.vigencia}") Duration vigencia) {
        return new MetricasDeAsientos(conteo, registro, RELOJ, vigencia);
    }

    /** reservasDeInventario crea la persistencia de las reservas */
    @Bean
    RepositorioReservas reservasDeInventario(JdbcClient jdbc) {
        return new ReservasJdbc(jdbc);
    }

    /** outboxDeInventario escribe ReservaCreada y ReservaExpirada en inventario.outbox con la correlación y la traza en curso */
    @Bean
    PublicadorEventos outboxDeInventario(JdbcClient jdbc) {
        return new OutboxJdbc(jdbc, Correlacion::actual, TrazasW3C::traceparentActual);
    }

    /** transaccionesDeInventario agrupa el cambio de estado y la Outbox en una transacción */
    @Bean
    Transacciones transaccionesDeInventario(PlatformTransactionManager gestor) {
        return new TransaccionesJdbc(gestor);
    }

    /** reservarAsiento crea el caso de uso que reserva un asiento por diez minutos */
    @Bean
    ReservarAsiento reservarAsiento(RepositorioAsientos asientos, RepositorioReservas reservas,
            PublicadorEventos eventos, Transacciones transacciones) {
        return new ReservarAsiento(asientos, reservas, eventos, transacciones, RELOJ);
    }

    /** consultarDisponibilidad crea el caso de uso que lista los asientos de un evento */
    @Bean
    ConsultarDisponibilidad consultarDisponibilidad(RepositorioAsientos asientos) {
        return new ConsultarDisponibilidad(asientos);
    }

    /** servicioDeInventario publica InventarioService en el puerto público */
    @Bean
    ServicioDeInventario servicioDeInventario(ConsultarDisponibilidad consultarDisponibilidad,
            ReservarAsiento reservarAsiento) {
        return new ServicioDeInventario(consultarDisponibilidad, reservarAsiento);
    }

    /** servidorInterno publica InventarioInternoService en su propio puerto, sin token y con su propio límite */
    @Bean
    ServidorInterno servidorInterno(GestionReservas gestionReservas, InterceptorDeCorrelacion correlacion,
            InterceptorDeMetricas metricas, InterceptorDeTrazas trazas, MeterRegistry registro,
            @Value("${spring.grpc.server.address}") String direccion,
            @Value("${ticketera.inventario.interno.puerto}") int puerto,
            @Value("${ticketera.inventario.interno.espera-apagado}") Duration esperaDeApagado,
            @Value("${ticketera.inventario.limite.interno.concurrentes}") int limite) {
        InetSocketAddress escucha = "*".equals(direccion)
                ? new InetSocketAddress(puerto)
                : new InetSocketAddress(direccion, puerto);
        InterceptorDeLimite limiteInterno = new InterceptorDeLimite(limite, registro, NOMBRE_LIMITE_INTERNO);
        return new ServidorInterno(escucha,
                cadenaInterna(new ServicioDeInventarioInterno(gestionReservas), limiteInterno, correlacion, metricas,
                        trazas),
                esperaDeApagado);
    }

    /**
     * cadenaInterna arma el servicio con la traza afuera, luego las métricas, la correlación y el límite pegado al
     * servicio
     */
    static ServerServiceDefinition cadenaInterna(BindableService servicio, InterceptorDeLimite limite,
            InterceptorDeCorrelacion correlacion, InterceptorDeMetricas metricas, InterceptorDeTrazas trazas) {
        return ServerInterceptors.intercept(servicio, limite, correlacion, metricas, trazas);
    }

    /** expirarReservas crea el caso de uso que vence las reservas pasadas de tiempo */
    @Bean
    ExpirarReservas expirarReservas(RepositorioAsientos asientos, RepositorioReservas reservas,
            PublicadorEventos eventos, Transacciones transacciones) {
        return new ExpirarReservas(asientos, reservas, eventos, transacciones, RELOJ);
    }

    /** tareaDeExpiracion programa la expiración de las reservas vencidas */
    @Bean
    TareaDeExpiracion tareaDeExpiracion(ExpirarReservas expirarReservas) {
        return new TareaDeExpiracion(expirarReservas);
    }

    /** gestionReservas es el puerto del orquestador de Órdenes: obtener la reserva vigente, confirmarla o liberarla */
    @Bean
    GestionReservas gestionReservas(RepositorioAsientos asientos, RepositorioReservas reservas,
            Transacciones transacciones) {
        return new GestionReservas(asientos, reservas, transacciones, RELOJ);
    }

    /** inicializarAsientos es el puerto con el que se crean los asientos de cada evento */
    @Bean
    InicializarAsientos inicializarAsientos(RepositorioAsientos asientos, Transacciones transacciones) {
        return new InicializarAsientos(asientos, transacciones);
    }
}
