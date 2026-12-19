package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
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
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.plataforma.configuracion.BaseDePrueba;
import ticketera.plataforma.configuracion.ModoDeMigracion;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.ResultadoConfirmacion;

/** AsientosVendidosTest confirma reservas sobre PostgreSQL real y compara el contador publicado con los asientos VENDIDO de la base */
@Testcontainers(disabledWithoutDocker = true)
class AsientosVendidosTest {

    /** POSTGRES es la base real */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** HTTP es el cliente que lee las métricas */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** CONTADOR es el inicio de la línea del contador, que no lleva etiquetas */
    private static final String CONTADOR = "ticketera_asientos_vendidos_total ";

    /** base es la base lógica migrada */
    private static BaseDePrueba base;

    /** contexto es el servicio completo */
    private static ConfigurableApplicationContext contexto;

    /** canal es el cliente del puerto interno */
    private static ManagedChannel canal;

    /** arrancar migra una base, levanta el servicio y abre el canal del puerto interno */
    @BeforeAll
    static void arrancar() throws Exception {
        base = BaseDePrueba.nueva(POSTGRES, "vendidos", true);
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();
        contexto = servicio();
        canal = Grpc.newChannelBuilderForAddress("127.0.0.1",
                contexto.getBean(ServidorInterno.class).puerto(), InsecureChannelCredentials.create()).build();
    }

    /** detener cierra el canal y la aplicación */
    @AfterAll
    static void detener() {
        canal.shutdownNow();
        contexto.close();
    }

    /** unaConfirmacionSumaUnoYRepetirlaNoSumaOtraVez verifica el reintento idempotente de la misma orden */
    @Test
    void unaConfirmacionSumaUnoYRepetirlaNoSumaOtraVez() throws Exception {
        UUID reserva = reservar(sembrar(1), 1);
        UUID orden = UUID.randomUUID();
        double contados = contados();
        long vendidos = vendidos();

        assertThat(confirmar(reserva, orden)).isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA);
        exigirDiferencia(contados, vendidos, 1);

        assertThat(confirmar(reserva, orden)).isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA);
        exigirDiferencia(contados, vendidos, 1);
    }

    /** unaConfirmacionQueNoCambiaNadaNoSuma verifica la reserva inexistente, la vencida, la liberada y la de otra orden */
    @Test
    void unaConfirmacionQueNoCambiaNadaNoSuma() throws Exception {
        String evento = sembrar(3);
        UUID vencida = reservar(evento, 1);
        base.ejecutar("UPDATE inventario.reservas SET creada_en = now() - interval '11 minutes',"
                + " expires_at = now() - interval '1 minute' WHERE reserva_id = '" + vencida + "'");
        UUID liberada = reservar(evento, 2);
        contexto.getBean(GestionReservas.class).liberar(liberada);
        UUID vendida = reservar(evento, 3);
        confirmar(vendida, UUID.randomUUID());
        double contados = contados();
        long vendidos = vendidos();

        assertThatThrownBy(() -> confirmar(UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));
        for (UUID reserva : List.of(vencida, liberada, vendida)) {
            assertThat(confirmar(reserva, UUID.randomUUID()))
                    .isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_NO_VIGENTE);
        }

        exigirDiferencia(contados, vendidos, 0);
    }

    /** siElCommitFallaNoSuma verifica que un asiento actualizado cuya transacción no se guarda no se cuenta */
    @Test
    void siElCommitFallaNoSuma() throws Exception {
        UUID reserva = reservar(sembrar(1), 1);
        UUID orden = UUID.randomUUID();
        double contados = contados();
        long vendidos = vendidos();
        base.ejecutar("CREATE FUNCTION inventario.fallar_al_guardar() RETURNS trigger LANGUAGE plpgsql"
                + " AS $$ BEGIN RAISE EXCEPTION 'falla forzada al guardar'; END $$");
        base.ejecutar("CREATE CONSTRAINT TRIGGER falla_al_guardar AFTER UPDATE ON inventario.asientos_evento"
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.estado = 'VENDIDO')"
                + " EXECUTE FUNCTION inventario.fallar_al_guardar()");
        try {
            assertThatThrownBy(() -> confirmar(reserva, orden)).isInstanceOf(StatusRuntimeException.class);
            exigirDiferencia(contados, vendidos, 0);
        } finally {
            base.ejecutar("DROP TRIGGER falla_al_guardar ON inventario.asientos_evento");
            base.ejecutar("DROP FUNCTION inventario.fallar_al_guardar()");
        }

        assertThat(confirmar(reserva, orden)).isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA);
        exigirDiferencia(contados, vendidos, 1);
    }

    /** siLaTransaccionSeRevierteNoSuma verifica el rollback pedido después de vender el asiento */
    @Test
    void siLaTransaccionSeRevierteNoSuma() throws Exception {
        UUID reserva = reservar(sembrar(1), 1);
        double contados = contados();
        long vendidos = vendidos();

        new TransactionTemplate(contexto.getBean(PlatformTransactionManager.class)).executeWithoutResult(estado -> {
            contexto.getBean(GestionReservas.class).confirmar(reserva, UUID.randomUUID());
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
        double contados = contados();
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
                assertThat(respuesta.get(30, TimeUnit.SECONDS))
                        .isEqualTo(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA);
            }
        } finally {
            hilos.shutdownNow();
        }

        exigirDiferencia(contados, vendidos, 40);
    }

    /** unServicioReiniciadoEmpiezaEnCero verifica que el contador no se reconstruye desde la base */
    @Test
    void unServicioReiniciadoEmpiezaEnCero() throws Exception {
        confirmar(reservar(sembrar(1), 1), UUID.randomUUID());
        assertThat(vendidos()).isPositive();

        try (ConfigurableApplicationContext nuevo = servicio()) {
            assertThat(contados(nuevo)).isZero();
        }
    }

    /** servicio arranca la aplicación con puertos libres, sin expiración ni publicación durante la prueba */
    private static ConfigurableApplicationContext servicio() {
        return new SpringApplicationBuilder(Aplicacion.class).run(base.argumentos(
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--ticketera.inventario.expiracion.intervalo=PT10M",
                "--ticketera.eventos.intervalo=10m",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1"));
    }

    /** sembrar crea un evento nuevo con la cantidad de asientos pedida y devuelve su id */
    private static String sembrar(int cantidad) throws SQLException {
        String evento = UUID.randomUUID().toString();
        base.ejecutar("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)"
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

    /** confirmar llama a ConfirmarReserva por el puerto interno */
    private static ResultadoConfirmacion confirmar(UUID reserva, UUID orden) {
        ConfirmarReservaResponse respuesta = InventarioInternoServiceGrpc.newBlockingStub(canal)
                .withDeadlineAfter(20, TimeUnit.SECONDS)
                .confirmarReserva(ConfirmarReservaRequest.newBuilder()
                        .setReservaId(reserva.toString())
                        .setOrdenId(orden.toString())
                        .build());
        return respuesta.getResultado();
    }

    /** exigirDiferencia comprueba que el contador y la base crecieron lo mismo desde las lecturas anteriores */
    private static void exigirDiferencia(double contados, long vendidos, long esperada) throws Exception {
        assertThat(vendidos() - vendidos).as("asientos VENDIDO en la base").isEqualTo(esperada);
        assertThat(contados() - contados).as("contador publicado").isEqualTo((double) esperada);
    }

    /** vendidos cuenta en la base los asientos en estado VENDIDO */
    private static long vendidos() throws SQLException {
        return Long.parseLong(base.consultar(
                "SELECT count(*) FROM inventario.asientos_evento WHERE estado = 'VENDIDO'").getFirst());
    }

    /** contados lee el contador del servicio compartido */
    private static double contados() throws IOException, InterruptedException {
        return contados(contexto);
    }

    /** contados lee el contador en /actuator/prometheus del servicio indicado */
    private static double contados(ConfigurableApplicationContext servicio) throws IOException, InterruptedException {
        int puerto = servicio.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        HttpResponse<String> respuesta = HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(respuesta.statusCode()).isEqualTo(200);
        return respuesta.body().lines()
                .filter(linea -> linea.startsWith(CONTADOR))
                .map(linea -> Double.parseDouble(linea.substring(CONTADOR.length())))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no se publica " + CONTADOR.strip()));
    }
}
