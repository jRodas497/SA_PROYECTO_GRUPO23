package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.plataforma.configuracion.BaseDePrueba;
import ticketera.plataforma.configuracion.ModoDeMigracion;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.PropiedadesDeSeguridad;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerReservaVigenteRequest;

/** MetricasDeLlamadasTest llama a los dos puertos gRPC y comprueba las series que publica /actuator/prometheus */
@Testcontainers(disabledWithoutDocker = true)
class MetricasDeLlamadasTest {

    /** POSTGRES es la base real, donde también se bloquean tablas para que una llamada tarde */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    /** HTTP es el cliente que lee las métricas */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** PUBLICO es el nombre del servicio del puerto público */
    private static final String PUBLICO = "ticketera.v1.InventarioService";

    /** INTERNO es el nombre del servicio del puerto interno */
    private static final String INTERNO = "ticketera.v1.InventarioInternoService";

    /** SERIE separa el nombre, las etiquetas y el valor de una línea de Prometheus */
    private static final Pattern SERIE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)\\{(.*)\\} (\\S+)$");

    /** ETIQUETA separa el nombre y el valor de cada etiqueta */
    private static final Pattern ETIQUETA = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"([^\"]*)\"");

    /** emisor publica el JWKS con el que se validan los tokens */
    private static EmisorDePrueba emisor;

    /** base es la base lógica migrada */
    private static BaseDePrueba base;

    /** contexto es el servicio completo */
    private static ConfigurableApplicationContext contexto;

    /** publico es el canal del puerto público */
    private static ManagedChannel publico;

    /** interno es el canal del puerto interno */
    private static ManagedChannel interno;

    /** arrancar migra una base, levanta el servicio y abre un canal a cada puerto */
    @BeforeAll
    static void arrancar() throws Exception {
        base = BaseDePrueba.nueva(POSTGRES, "llamadas", true);
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();
        emisor = new EmisorDePrueba(LLAVE);
        PropiedadesDeSeguridad seguridad = emisor.propiedades();
        contexto = new SpringApplicationBuilder(Aplicacion.class).run(base.argumentos(
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--ticketera.inventario.expiracion.intervalo=PT10M",
                "--ticketera.eventos.intervalo=10m",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1",
                "--ticketera.seguridad.emisor=" + seguridad.emisor(),
                "--ticketera.seguridad.jwks-uri=" + seguridad.jwksUri(),
                "--ticketera.seguridad.audiencia=" + seguridad.audiencia(),
                "--ticketera.seguridad.jwks-tiempo-limite=2s"));
        publico = canal(contexto.getBean(GrpcServerLifecycle.class).getPort());
        interno = canal(contexto.getBean(ServidorInterno.class).puerto());
    }

    /** detener cierra los canales, la aplicación y el emisor */
    @AfterAll
    static void detener() {
        publico.shutdownNow();
        interno.shutdownNow();
        contexto.close();
        emisor.close();
    }

    /** elPuertoPublicoCuentaLasAceptadasYLasRechazadasSinToken verifica OK y Unauthenticated */
    @Test
    void elPuertoPublicoCuentaLasAceptadasYLasRechazadasSinToken() throws Exception {
        Map<String, Double> antes = contadas(PUBLICO, "ObtenerDisponibilidad");
        double duraciones = duraciones(PUBLICO, "ObtenerDisponibilidad");

        comprador().withDeadlineAfter(10, TimeUnit.SECONDS)
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento-1").build());
        assertThatThrownBy(() -> InventarioServiceGrpc.newBlockingStub(publico)
                .obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance()))
                .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                        assertThat(falla.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));

        assertThat(diferencia(antes, contadas(PUBLICO, "ObtenerDisponibilidad")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("OK", 1.0, "Unauthenticated", 1.0));
        assertThat(duraciones(PUBLICO, "ObtenerDisponibilidad") - duraciones).isEqualTo(2.0);
    }

    /** elPuertoInternoCuentaConLasMismasEtiquetas verifica NotFound e InvalidArgument */
    @Test
    void elPuertoInternoCuentaConLasMismasEtiquetas() throws Exception {
        Map<String, Double> antes = contadas(INTERNO, "ObtenerReservaVigente");
        double duraciones = duraciones(INTERNO, "ObtenerReservaVigente");

        exigirCodigo(Status.Code.NOT_FOUND, () -> InventarioInternoServiceGrpc.newBlockingStub(interno)
                .obtenerReservaVigente(reservaInexistente()));
        exigirCodigo(Status.Code.INVALID_ARGUMENT, () -> InventarioInternoServiceGrpc.newBlockingStub(interno)
                .obtenerReservaVigente(ObtenerReservaVigenteRequest.getDefaultInstance()));

        assertThat(diferencia(antes, contadas(INTERNO, "ObtenerReservaVigente")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("NotFound", 1.0, "InvalidArgument", 1.0));
        assertThat(duraciones(INTERNO, "ObtenerReservaVigente") - duraciones).isEqualTo(2.0);
    }

    /** elPlazoVencidoEnElPuertoPublicoSumaUnaSolaVez verifica DeadlineExceeded con la base detenida */
    @Test
    void elPlazoVencidoEnElPuertoPublicoSumaUnaSolaVez() throws Exception {
        exigirUnaSolaPorFueraDeTiempo(PUBLICO, "ObtenerDisponibilidad", "inventario.asientos_evento",
                () -> comprador().withDeadlineAfter(1, TimeUnit.SECONDS)
                        .obtenerDisponibilidad(ObtenerDisponibilidadRequest.newBuilder()
                                .setEventoId("evento-1")
                                .build()));
    }

    /** elPlazoVencidoEnElPuertoInternoSumaUnaSolaVez verifica DeadlineExceeded por el otro puerto */
    @Test
    void elPlazoVencidoEnElPuertoInternoSumaUnaSolaVez() throws Exception {
        exigirUnaSolaPorFueraDeTiempo(INTERNO, "ObtenerReservaVigente", "inventario.reservas",
                () -> InventarioInternoServiceGrpc.newBlockingStub(interno)
                        .withDeadlineAfter(1, TimeUnit.SECONDS)
                        .obtenerReservaVigente(reservaInexistente()));
    }

    /** laCancelacionDelClienteSumaUnaSolaVez verifica Canceled cuando el cliente desiste con la llamada en curso */
    @Test
    void laCancelacionDelClienteSumaUnaSolaVez() throws Exception {
        Map<String, Double> antes = contadas(INTERNO, "ObtenerReservaVigente");
        double duraciones = duraciones(INTERNO, "ObtenerReservaVigente");

        try (Connection bloqueo = conectar();
                Statement sentencia = bloqueo.createStatement();
                Context.CancellableContext cancelable = Context.current().withCancellation()) {
            bloqueo.setAutoCommit(false);
            sentencia.execute("LOCK TABLE inventario.reservas IN ACCESS EXCLUSIVE MODE");
            Runnable consulta = () -> InventarioInternoServiceGrpc.newBlockingStub(interno)
                    .obtenerReservaVigente(reservaInexistente());
            CompletableFuture<Void> llamada = CompletableFuture.runAsync(cancelable.wrap(consulta));
            esperar(() -> esperandoBloqueo() > 0);
            cancelable.cancel(null);
            assertThatThrownBy(llamada::join).hasMessageContaining("CANCELLED");
            bloqueo.rollback();
        }

        exigirUnaSola(INTERNO, "ObtenerReservaVigente", antes, duraciones, "Canceled");
    }

    /** elHistogramaTieneLosBucketsAcordados verifica los límites en segundos y las etiquetas de cada serie */
    @Test
    void elHistogramaTieneLosBucketsAcordados() throws Exception {
        exigirCodigo(Status.Code.INVALID_ARGUMENT, () -> InventarioInternoServiceGrpc.newBlockingStub(interno)
                .obtenerReservaVigente(ObtenerReservaVigenteRequest.getDefaultInstance()));
        String texto = metricas();

        assertThat(series(texto, "grpc_server_handling_seconds_bucket").stream()
                .filter(serie -> INTERNO.equals(serie.etiquetas().get("grpc_service"))
                        && "ObtenerReservaVigente".equals(serie.etiquetas().get("grpc_method")))
                .map(serie -> serie.etiquetas().get("le"))
                .map(limite -> "+Inf".equals(limite) ? Double.POSITIVE_INFINITY : Double.parseDouble(limite)))
                .containsExactly(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0,
                        Double.POSITIVE_INFINITY);
        assertThat(series(texto, "grpc_server_handling_seconds_bucket")).allSatisfy(serie ->
                assertThat(serie.etiquetas()).containsOnlyKeys("grpc_method", "grpc_service", "le"));
        assertThat(series(texto, "grpc_server_handled_total")).isNotEmpty().allSatisfy(serie ->
                assertThat(serie.etiquetas()).containsOnlyKeys("grpc_code", "grpc_method", "grpc_service"));
        assertThat(texto).doesNotContainPattern("[{,]servicio=\"");
    }

    /** laSaludTambienSeCuenta verifica que las sondas quedan bajo su propio servicio */
    @Test
    void laSaludTambienSeCuenta() throws Exception {
        Map<String, Double> antes = contadas("grpc.health.v1.Health", "Check");

        HealthGrpc.newBlockingStub(publico).check(HealthCheckRequest.getDefaultInstance());

        assertThat(diferencia(antes, contadas("grpc.health.v1.Health", "Check")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("OK", 1.0));
    }

    /** exigirUnaSolaPorFueraDeTiempo bloquea la tabla, deja vencer la llamada y comprueba que se cuenta una vez */
    private static void exigirUnaSolaPorFueraDeTiempo(String servicio, String metodo, String tabla, Runnable llamada)
            throws Exception {
        Map<String, Double> antes = contadas(servicio, metodo);
        double duraciones = duraciones(servicio, metodo);

        try (Connection bloqueo = conectar(); Statement sentencia = bloqueo.createStatement()) {
            bloqueo.setAutoCommit(false);
            sentencia.execute("LOCK TABLE " + tabla + " IN ACCESS EXCLUSIVE MODE");
            exigirCodigo(Status.Code.DEADLINE_EXCEEDED, llamada);
            bloqueo.rollback();
        }

        exigirUnaSola(servicio, metodo, antes, duraciones, "DeadlineExceeded");
    }

    /** exigirUnaSola espera a que el servicio termine la llamada y comprueba que sumó una sola vez con el código dado */
    private static void exigirUnaSola(String servicio, String metodo, Map<String, Double> antes, double duraciones,
            String codigo) throws Exception {
        esperar(() -> esperandoBloqueo() == 0 && leer(servicio, metodo).containsKey(codigo));
        Thread.sleep(500);

        assertThat(diferencia(antes, contadas(servicio, metodo)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(codigo, 1.0));
        assertThat(duraciones(servicio, metodo) - duraciones).isEqualTo(1.0);
    }

    /** contadas devuelve cuántas llamadas del método se han contado con cada código */
    private static Map<String, Double> contadas(String servicio, String metodo)
            throws IOException, InterruptedException {
        Map<String, Double> porCodigo = new TreeMap<>();
        for (Serie serie : series(metricas(), "grpc_server_handled_total")) {
            if (servicio.equals(serie.etiquetas().get("grpc_service"))
                    && metodo.equals(serie.etiquetas().get("grpc_method"))) {
                porCodigo.put(serie.etiquetas().get("grpc_code"), serie.valor());
            }
        }
        return porCodigo;
    }

    /** leer es contadas sin excepciones comprobadas, para usarla en una condición */
    private static Map<String, Double> leer(String servicio, String metodo) {
        try {
            return contadas(servicio, metodo);
        } catch (IOException | InterruptedException falla) {
            throw new IllegalStateException(falla);
        }
    }

    /** duraciones devuelve cuántas duraciones del método se han medido */
    private static double duraciones(String servicio, String metodo) throws IOException, InterruptedException {
        return series(metricas(), "grpc_server_handling_seconds_count").stream()
                .filter(serie -> servicio.equals(serie.etiquetas().get("grpc_service"))
                        && metodo.equals(serie.etiquetas().get("grpc_method")))
                .mapToDouble(Serie::valor)
                .sum();
    }

    /** diferencia devuelve lo que creció cada código entre dos lecturas */
    private static Map<String, Double> diferencia(Map<String, Double> antes, Map<String, Double> despues) {
        Map<String, Double> crecio = new LinkedHashMap<>();
        despues.forEach((codigo, valor) -> {
            double delta = valor - antes.getOrDefault(codigo, 0.0);
            if (delta != 0) {
                crecio.put(codigo, delta);
            }
        });
        return crecio;
    }

    /** series devuelve las líneas de una métrica con sus etiquetas y su valor */
    private static List<Serie> series(String texto, String nombre) {
        return texto.lines()
                .map(SERIE::matcher)
                .filter(Matcher::matches)
                .filter(linea -> linea.group(1).equals(nombre))
                .map(linea -> {
                    Map<String, String> etiquetas = new LinkedHashMap<>();
                    Matcher etiqueta = ETIQUETA.matcher(linea.group(2));
                    while (etiqueta.find()) {
                        etiquetas.put(etiqueta.group(1), etiqueta.group(2));
                    }
                    return new Serie(etiquetas, Double.parseDouble(linea.group(3)));
                })
                .toList();
    }

    /** metricas lee la ruta de Prometheus por el puerto HTTP */
    private static String metricas() throws IOException, InterruptedException {
        int puerto = contexto.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        HttpResponse<String> respuesta = HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(respuesta.statusCode()).isEqualTo(200);
        return respuesta.body();
    }

    /** comprador devuelve el cliente público con un token válido de comprador */
    private static InventarioServiceGrpc.InventarioServiceBlockingStub comprador() {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos("comprador")));
        return InventarioServiceGrpc.newBlockingStub(publico)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    /** reservaInexistente arma una consulta válida de una reserva que no está en la base */
    private static ObtenerReservaVigenteRequest reservaInexistente() {
        return ObtenerReservaVigenteRequest.newBuilder()
                .setReservaId(UUID.randomUUID().toString())
                .setCompradorId("comprador-1")
                .build();
    }

    /** exigirCodigo comprueba el código con que falla una llamada */
    private static void exigirCodigo(Status.Code codigo, Runnable llamada) {
        assertThatThrownBy(llamada::run)
                .isInstanceOfSatisfying(StatusRuntimeException.class, falla ->
                        assertThat(falla.getStatus().getCode()).isEqualTo(codigo));
    }

    /** esperandoBloqueo cuenta las consultas del servicio detenidas por un bloqueo */
    private static int esperandoBloqueo() {
        try (Connection conexion = conectar();
                Statement sentencia = conexion.createStatement();
                var filas = sentencia.executeQuery("SELECT count(*) FROM pg_stat_activity"
                        + " WHERE datname = current_database() AND wait_event_type = 'Lock'")) {
            filas.next();
            return filas.getInt(1);
        } catch (SQLException falla) {
            throw new IllegalStateException(falla);
        }
    }

    /** conectar abre una conexión directa a la base de la prueba */
    private static Connection conectar() throws SQLException {
        Map<String, String> variables = base.variables();
        return DriverManager.getConnection("jdbc:postgresql://" + variables.get("POSTGRES_HOST") + ":"
                        + variables.get("POSTGRES_PUERTO") + "/" + variables.get("POSTGRES_BASE"),
                variables.get("POSTGRES_USUARIO"), variables.get("POSTGRES_CONTRASENA"));
    }

    /** esperar repite la condición hasta que se cumple o pasan veinte segundos */
    private static void esperar(BooleanSupplier condicion) throws InterruptedException {
        long limite = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condicion.getAsBoolean()) {
            assertThat(System.nanoTime()).as("la condición no se cumplió en 20 s").isLessThan(limite);
            Thread.sleep(100);
        }
    }

    /** canal abre un cliente sin cifrado hacia un puerto local */
    private static ManagedChannel canal(int puerto) {
        return Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
    }

    /** Serie es una línea de una métrica ya separada en etiquetas y valor */
    private record Serie(Map<String, String> etiquetas, double valor) {
    }
}
