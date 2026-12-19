package ticketera.plataforma.configuracion;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.GrpcServerFactory;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.OutboxJdbc;
import ticketera.inventario.adaptador.persistencia.ReservasJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.adaptador.programacion.TareaDeExpiracion;
import ticketera.inventario.aplicacion.DistribucionDeEventos;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.dominio.Reserva;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.outbox.PublicadorDeOutbox;

/** ModoDeSiembraTest comprueba que sembrar crea solo los asientos que faltan sobre PostgreSQL real y termina con el código que corresponde */
@Testcontainers(disabledWithoutDocker = true)
class ModoDeSiembraTest {

    /** POSTGRES es la base real; cada prueba crea en ella una base lógica propia */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** ASIENTOS devuelve cada asiento con su estado, su reserva y su versión, en un orden fijo */
    private static final String ASIENTOS = "SELECT concat_ws('|', evento_id, asiento_id, estado, reserva_id, version)"
            + " FROM inventario.asientos_evento ORDER BY 1";

    /** Salida es lo que dejó el proceso: su código y lo que escribió */
    private record Salida(int codigo, String texto) {
    }

    /** soloElArgumentoSembrarPideEsteModo verifica la detección entre los argumentos */
    @Test
    void soloElArgumentoSembrarPideEsteModo() {
        assertThat(ModoDeSiembra.pedido(new String[] {"--spring.main.banner-mode=off", "sembrar"})).isTrue();
        assertThat(ModoDeSiembra.pedido(new String[] {"--sembrar=false", "Sembrar", "migrar"})).isFalse();
    }

    /** elProcesoSiembraYTerminaSinAbrirPuertos ejecuta la clase principal como un Job, con los dos puertos ocupados */
    @Test
    void elProcesoSiembraYTerminaSinAbrirPuertos() throws Exception {
        BaseDePrueba base = migrada("siembra_como_job");

        Salida salida = ejecutarProceso(base, ModoDeSiembra.ARGUMENTO);

        assertThat(salida.codigo()).as(salida.texto()).isZero();
        assertThat(salida.texto()).contains("Siembra terminada").doesNotContain("publicador-outbox", "scheduling-");
        assertThat(base.consultar("SELECT concat_ws(' ', estado, count(*)) FROM inventario.asientos_evento"
                + " GROUP BY estado")).containsExactly("DISPONIBLE 1216");
        assertThat(base.consultar("SELECT count(*) FROM inventario.outbox")).containsExactly("0");
    }

    /** sembrarOtraVezNoDuplicaNiTocaLosAsientosTomados verifica que un reservado y un vendido quedan como estaban */
    @Test
    void sembrarOtraVezNoDuplicaNiTocaLosAsientosTomados() throws SQLException {
        BaseDePrueba base = migrada("siembra_repetida");
        assertThat(ModoDeSiembra.ejecutar(base.argumentos())).isZero();
        reservarUnoYVenderOtro(base);
        List<String> antes = base.consultar(ASIENTOS);

        assertThat(ModoDeSiembra.ejecutar(base.argumentos())).isZero();

        assertThat(base.consultar(ASIENTOS)).hasSize(1216).isEqualTo(antes);
        assertThat(base.consultar("SELECT estado FROM inventario.asientos_evento WHERE estado <> 'DISPONIBLE'"
                + " ORDER BY 1")).containsExactly("RESERVADO", "VENDIDO");
    }

    /** sinLasTablasTerminaConErrorYNoLasCrea verifica que sembrar no migra */
    @Test
    void sinLasTablasTerminaConErrorYNoLasCrea() throws SQLException {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "siembra_sin_tablas", true);

        assertThat(ModoDeSiembra.ejecutar(base.argumentos())).isEqualTo(1);
        assertThat(base.tablas()).isEmpty();
    }

    /** pedirMigrarYSembrarJuntosTerminaSinHacerNada verifica que el proceso no elige uno de los dos por su cuenta */
    @Test
    void pedirMigrarYSembrarJuntosTerminaSinHacerNada() throws Exception {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "dos_modos", true);

        Salida salida = ejecutarProceso(base, ModoDeMigracion.ARGUMENTO, ModoDeSiembra.ARGUMENTO);

        assertThat(salida.codigo()).as(salida.texto()).isEqualTo(1);
        assertThat(salida.texto()).contains("no los dos a la vez");
        assertThat(base.tablas()).isEmpty();
    }

    /** elContextoNoTieneServidoresNiTareas verifica que el modo no levanta gRPC, publicador ni expiración */
    @Test
    void elContextoNoTieneServidoresNiTareas() throws SQLException {
        BaseDePrueba base = migrada("siembra_contexto");

        try (ConfigurableApplicationContext contexto = ModoDeSiembra.contexto(base.argumentos())) {
            for (Class<?> tipo : List.of(GrpcServerFactory.class, GrpcServerLifecycle.class, ServidorInterno.class,
                    PublicadorDeOutbox.class, TareaDeExpiracion.class)) {
                assertThat(contexto.getBeanNamesForType(tipo)).as(tipo.getSimpleName()).isEmpty();
            }
            assertThat(base.consultar("SELECT count(*) FROM inventario.asientos_evento")).containsExactly("0");
        }
    }

    /** migrada crea una base lógica con las tablas del servicio */
    private static BaseDePrueba migrada(String nombre) throws SQLException {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, nombre, true);
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();
        return base;
    }

    /** reservarUnoYVenderOtro toma dos asientos de la final con los casos de uso reales */
    private static void reservarUnoYVenderOtro(BaseDePrueba base) {
        try (ConfigurableApplicationContext contexto = ModoDeSiembra.contexto(base.argumentos())) {
            DataSource fuente = contexto.getBean(DataSource.class);
            JdbcClient jdbc = JdbcClient.create(fuente);
            AsientosJdbc asientos = new AsientosJdbc(jdbc);
            ReservasJdbc reservas = new ReservasJdbc(jdbc);
            TransaccionesJdbc transacciones = new TransaccionesJdbc(new DataSourceTransactionManager(fuente));
            ReservarAsiento reservar = new ReservarAsiento(
                    asientos, reservas, new OutboxJdbc(jdbc), transacciones, Clock.systemUTC());
            DistribucionDeEventos.Evento laFinal = DistribucionDeEventos.EVENTOS.getLast();

            reservar.ejecutar(new ReservarAsiento.Solicitud(
                    "comprador-1", laFinal.eventoId(), laFinal.asientos().get(0).asientoId(), "solicitud-1"));
            Reserva porVender = reservar.ejecutar(new ReservarAsiento.Solicitud(
                    "comprador-2", laFinal.eventoId(), laFinal.asientos().get(1).asientoId(), "solicitud-2"));
            new GestionReservas(asientos, reservas, transacciones, Clock.systemUTC())
                    .confirmar(porVender.reservaId(), UUID.randomUUID());
        }
    }

    /** ejecutarProceso corre la clase principal en otra máquina virtual, con los dos puertos del servicio ocupados */
    private static Salida ejecutarProceso(BaseDePrueba base, String... argumentos)
            throws IOException, InterruptedException {
        try (ServerSocket publico = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ServerSocket interno = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            List<String> comando = new ArrayList<>(List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"),
                    Aplicacion.class.getName()));
            comando.addAll(List.of(argumentos));
            ProcessBuilder constructor = new ProcessBuilder(comando).redirectErrorStream(true);
            constructor.environment().putAll(base.variables());
            constructor.environment().putAll(Map.of(
                    "SPRING_GRPC_SERVER_PORT", String.valueOf(publico.getLocalPort()),
                    "TICKETERA_INVENTARIO_INTERNO_PUERTO", String.valueOf(interno.getLocalPort())));

            Process proceso = constructor.start();
            String texto = new String(proceso.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(proceso.waitFor(60, TimeUnit.SECONDS)).isTrue();
            return new Salida(proceso.exitValue(), texto);
        }
    }
}
