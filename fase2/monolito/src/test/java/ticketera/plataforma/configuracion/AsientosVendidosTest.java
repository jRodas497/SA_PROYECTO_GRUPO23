package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.GestionReservas.ResultadoConfirmacion;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.plataforma.Aplicacion;

/** AsientosVendidosTest confirma reservas sobre PostgreSQL real y compara el contador publicado con los asientos VENDIDO de la base */
@Testcontainers(disabledWithoutDocker = true)
class AsientosVendidosTest {

    /** POSTGRES es la base real */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** HTTP es el cliente que lee las métricas */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** BASE es el nombre de la base lógica de la prueba */
    private static final String BASE = "vendidos";

    /** CONTADOR es el inicio de la línea del contador, que no lleva etiquetas */
    private static final String CONTADOR = "ticketera_asientos_vendidos_total ";

    /** contexto es el monolito completo con Inventario en proceso */
    private static ConfigurableApplicationContext contexto;

    /** arrancar prepara la base y levanta el monolito */
    @BeforeAll
    static void arrancar() throws SQLException {
        try (Connection conexion = conexion(POSTGRES.getDatabaseName());
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE DATABASE " + BASE);
        }
        for (String modulo : ModulosDePersistencia.NOMBRES) {
            ejecutar("CREATE SCHEMA " + modulo);
        }
        contexto = monolito();
    }

    /** detener cierra la aplicación */
    @AfterAll
    static void detener() {
        contexto.close();
    }

    /** unaConfirmacionSumaUnoYRepetirlaNoSumaOtraVez verifica el reintento idempotente de la misma orden */
    @Test
    void unaConfirmacionSumaUnoYRepetirlaNoSumaOtraVez() throws Exception {
        UUID reserva = reservar(sembrar(1), 1);
        UUID orden = UUID.randomUUID();
        double contados = contados(contexto);
        long vendidos = vendidos();

        assertEquals(ResultadoConfirmacion.CONFIRMADA, confirmar(reserva, orden));
        exigirDiferencia(contados, vendidos, 1);

        assertEquals(ResultadoConfirmacion.CONFIRMADA, confirmar(reserva, orden));
        exigirDiferencia(contados, vendidos, 1);
    }

    /** unaConfirmacionQueNoCambiaNadaNoSuma verifica la reserva inexistente, la vencida, la liberada y la de otra orden */
    @Test
    void unaConfirmacionQueNoCambiaNadaNoSuma() throws Exception {
        String evento = sembrar(3);
        UUID vencida = reservar(evento, 1);
        ejecutar("UPDATE inventario.reservas SET creada_en = now() - interval '11 minutes',"
                + " expires_at = now() - interval '1 minute' WHERE reserva_id = '" + vencida + "'");
        UUID liberada = reservar(evento, 2);
        contexto.getBean(GestionReservas.class).liberar(liberada);
        UUID vendida = reservar(evento, 3);
        confirmar(vendida, UUID.randomUUID());
        double contados = contados(contexto);
        long vendidos = vendidos();

        assertThrows(ErrorInventario.class, () -> confirmar(UUID.randomUUID(), UUID.randomUUID()));
        for (UUID reserva : List.of(vencida, liberada, vendida)) {
            assertEquals(ResultadoConfirmacion.NO_VIGENTE, confirmar(reserva, UUID.randomUUID()));
        }

        exigirDiferencia(contados, vendidos, 0);
    }

    /** siElCommitFallaNoSuma verifica que un asiento actualizado cuya transacción no se guarda no se cuenta */
    @Test
    void siElCommitFallaNoSuma() throws Exception {
        UUID reserva = reservar(sembrar(1), 1);
        UUID orden = UUID.randomUUID();
        double contados = contados(contexto);
        long vendidos = vendidos();
        ejecutar("CREATE FUNCTION inventario.fallar_al_guardar() RETURNS trigger LANGUAGE plpgsql"
                + " AS $$ BEGIN RAISE EXCEPTION 'falla forzada al guardar'; END $$");
        ejecutar("CREATE CONSTRAINT TRIGGER falla_al_guardar AFTER UPDATE ON inventario.asientos_evento"
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.estado = 'VENDIDO')"
                + " EXECUTE FUNCTION inventario.fallar_al_guardar()");
        try {
            assertThrows(RuntimeException.class, () -> confirmar(reserva, orden));
            exigirDiferencia(contados, vendidos, 0);
        } finally {
            ejecutar("DROP TRIGGER falla_al_guardar ON inventario.asientos_evento");
            ejecutar("DROP FUNCTION inventario.fallar_al_guardar()");
        }

        assertEquals(ResultadoConfirmacion.CONFIRMADA, confirmar(reserva, orden));
        exigirDiferencia(contados, vendidos, 1);
    }

    /** siLaTransaccionSeRevierteNoSuma verifica el rollback pedido después de vender el asiento */
    @Test
    void siLaTransaccionSeRevierteNoSuma() throws Exception {
        UUID reserva = reservar(sembrar(1), 1);
        double contados = contados(contexto);
        long vendidos = vendidos();

        new TransactionTemplate(contexto.getBean(PlatformTransactionManager.class)).executeWithoutResult(estado -> {
            assertEquals(ResultadoConfirmacion.CONFIRMADA, confirmar(reserva, UUID.randomUUID()));
            estado.setRollbackOnly();
        });

        exigirDiferencia(contados, vendidos, 0);
    }

    /** lasConfirmacionesConcurrentesSumanLoConfirmado verifica cuarenta asientos, cada uno confirmado dos veces a la vez */
    @Test
    void lasConfirmacionesConcurrentesSumanLoConfirmado() throws Exception {
        String evento = sembrar(40);
        List<UUID> reservas = new ArrayList<>();
        for (int numero = 1; numero <= 40; numero++) {
            reservas.add(reservar(evento, numero));
        }
        double contados = contados(contexto);
        long vendidos = vendidos();

        ExecutorService hilos = Executors.newFixedThreadPool(8);
        try {
            List<Future<ResultadoConfirmacion>> respuestas = new ArrayList<>();
            for (UUID reserva : reservas) {
                UUID orden = UUID.randomUUID();
                respuestas.add(hilos.submit(() -> confirmar(reserva, orden)));
                respuestas.add(hilos.submit(() -> confirmar(reserva, orden)));
            }
            for (Future<ResultadoConfirmacion> respuesta : respuestas) {
                assertEquals(ResultadoConfirmacion.CONFIRMADA, respuesta.get(30, TimeUnit.SECONDS));
            }
        } finally {
            hilos.shutdownNow();
        }

        exigirDiferencia(contados, vendidos, 40);
    }

    /** unMonolitoReiniciadoEmpiezaEnCero verifica que el contador no se reconstruye desde la base */
    @Test
    void unMonolitoReiniciadoEmpiezaEnCero() throws Exception {
        confirmar(reservar(sembrar(1), 1), UUID.randomUUID());
        assertTrue(vendidos() > 0);

        try (ConfigurableApplicationContext nuevo = monolito()) {
            assertEquals(0.0, contados(nuevo));
        }
    }

    /** conElDestinoGrpcLaSerieNoExiste verifica que sin Inventario en proceso no hay repositorio ni contador */
    @Test
    void conElDestinoGrpcLaSerieNoExiste() throws Exception {
        try (ConfigurableApplicationContext remoto = monolito("--ticketera.inventario.destino=grpc")) {
            assertEquals(0, remoto.getBeanNamesForType(RepositorioAsientos.class).length);
            String texto = metricas(remoto);

            assertTrue(texto.contains("# TYPE jvm_memory_used_bytes gauge"));
            assertFalse(texto.contains("ticketera_asientos_vendidos"));
        }
    }

    /** monolito arranca la aplicación real con puertos libres y con Kafka, el registro y Redis cerrados */
    private static ConfigurableApplicationContext monolito(String... extra) {
        List<String> argumentos = new ArrayList<>(List.of(
                "--POSTGRES_HOST=" + POSTGRES.getHost(),
                "--POSTGRES_PUERTO=" + POSTGRES.getMappedPort(5432),
                "--POSTGRES_BASE=" + BASE,
                "--POSTGRES_USUARIO=" + POSTGRES.getUsername(),
                "--POSTGRES_CONTRASENA=" + POSTGRES.getPassword(),
                "--spring.grpc.server.port=0",
                "--spring.data.redis.port=1",
                "--ticketera.eventos.intervalo=10m",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1"));
        argumentos.addAll(List.of(extra));
        return new SpringApplicationBuilder(Aplicacion.class)
                .initializers(SinClasesDePrueba::en)
                .run(argumentos.toArray(String[]::new));
    }

    /** sembrar crea un evento nuevo con la cantidad de asientos pedida y devuelve su id */
    private static String sembrar(int cantidad) throws SQLException {
        String evento = UUID.randomUUID().toString();
        ejecutar("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)"
                + " SELECT '" + evento + "', 'A-' || n, 'zona-1', 'General', 'A', n"
                + " FROM generate_series(1, " + cantidad + ") AS n");
        return evento;
    }

    /** reservar reserva un asiento del evento y devuelve el id de la reserva */
    private static UUID reservar(String evento, int numero) {
        return contexto.getBean(ReservarAsiento.class)
                .ejecutar(new ReservarAsiento.Solicitud(
                        "comprador-1", evento, "A-" + numero, UUID.randomUUID().toString()))
                .reservaId();
    }

    /** confirmar ejecuta el caso de uso que usa Órdenes cuando el pago se aprueba */
    private static ResultadoConfirmacion confirmar(UUID reserva, UUID orden) {
        return contexto.getBean(GestionReservas.class).confirmar(reserva, orden);
    }

    /** exigirDiferencia comprueba que el contador y la base crecieron lo mismo desde las lecturas anteriores */
    private static void exigirDiferencia(double contados, long vendidos, long esperada) throws Exception {
        assertEquals(esperada, vendidos() - vendidos, "asientos VENDIDO en la base");
        assertEquals((double) esperada, contados(contexto) - contados, "contador publicado");
    }

    /** vendidos cuenta en la base los asientos en estado VENDIDO */
    private static long vendidos() throws SQLException {
        try (Connection conexion = conexion(BASE);
                Statement sentencia = conexion.createStatement();
                ResultSet filas = sentencia.executeQuery(
                        "SELECT count(*) FROM inventario.asientos_evento WHERE estado = 'VENDIDO'")) {
            filas.next();
            return filas.getLong(1);
        }
    }

    /** contados lee el contador en /actuator/prometheus del monolito indicado */
    private static double contados(ConfigurableApplicationContext monolito) throws IOException, InterruptedException {
        return metricas(monolito).lines()
                .filter(linea -> linea.startsWith(CONTADOR))
                .map(linea -> Double.parseDouble(linea.substring(CONTADOR.length())))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no se publica " + CONTADOR.strip()));
    }

    /** metricas lee la ruta de Prometheus por el puerto HTTP */
    private static String metricas(ConfigurableApplicationContext monolito) throws IOException, InterruptedException {
        int puerto = monolito.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        HttpResponse<String> respuesta = HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, respuesta.statusCode());
        return respuesta.body();
    }

    /** ejecutar corre una sentencia sin resultado en la base de la prueba */
    private static void ejecutar(String sql) throws SQLException {
        try (Connection conexion = conexion(BASE); Statement sentencia = conexion.createStatement()) {
            sentencia.execute(sql);
        }
    }

    /** conexion abre una conexión directa a una base del contenedor */
    private static Connection conexion(String base) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(5432) + "/" + base, POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
