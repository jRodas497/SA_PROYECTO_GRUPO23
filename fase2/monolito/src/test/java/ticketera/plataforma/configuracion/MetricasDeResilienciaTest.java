package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.ordenes.adaptador.pagos.PagosSinRespuesta;
import ticketera.ordenes.adaptador.pagos.ReversionSinPago;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.Confirmacion;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.Aplicacion;
import ticketera.plataforma.resiliencia.ProteccionDeLlamadas;
import ticketera.v1.CobrarOrdenRequest;
import ticketera.v1.CobrarOrdenResponse;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.ConsultarPagoRequest;
import ticketera.v1.ConsultarPagoResponse;
import ticketera.v1.EstadoPago;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.Pago;
import ticketera.v1.PagosServiceGrpc;
import ticketera.v1.ResultadoConfirmacion;
import ticketera.v1.ResultadoReversion;
import ticketera.v1.RevertirPagoRequest;
import ticketera.v1.RevertirPagoResponse;

/**
 * MetricasDeResilienciaTest arranca el monolito real con Pagos e Inventario por grpc, contra servidores en proceso, y
 * comprueba en la salida de Prometheus las series de circuito, bulkhead y reintentos y el contador de rechazos
 */
@Testcontainers(disabledWithoutDocker = true)
class MetricasDeResilienciaTest {

    /** POSTGRES es la base real, necesaria para que arranque el monolito completo */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** HTTP es el cliente que lee las métricas */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** SERIE separa el nombre, las etiquetas y el valor de una línea de Prometheus */
    private static final Pattern SERIE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)\\{(.*)\\} (\\S+)$");

    /** ETIQUETA separa el nombre y el valor de cada etiqueta */
    private static final Pattern ETIQUETA = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"([^\"]*)\"");

    /** BASE es el nombre de la base lógica de la prueba */
    private static final String BASE = "metricas_resiliencia";

    private static final AtomicReference<Consumer<StreamObserver<CobrarOrdenResponse>>> AL_COBRAR =
            new AtomicReference<>();
    private static final AtomicReference<Consumer<StreamObserver<ConsultarPagoResponse>>> AL_CONSULTAR =
            new AtomicReference<>();
    private static final AtomicReference<Consumer<StreamObserver<RevertirPagoResponse>>> AL_REVERTIR =
            new AtomicReference<>();
    private static final AtomicReference<Consumer<StreamObserver<ConfirmarReservaResponse>>> AL_CONFIRMAR =
            new AtomicReference<>();

    private static Server pagos;
    private static Server inventario;
    private static ConfigurableApplicationContext contexto;
    private static int puertoDeMetricas;

    private final ExecutorService hilos = Executors.newCachedThreadPool();

    /** Serie es una línea de una métrica ya separada en nombre, etiquetas y valor */
    private record Serie(String nombre, Map<String, String> etiquetas, double valor) {
    }

    /** arrancar levanta los dos servidores en proceso y el monolito con ambos destinos por grpc */
    @BeforeAll
    static void arrancar() throws Exception {
        pagos = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new PagosFalso()).build().start();
        inventario = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new InventarioFalso()).build().start();
        crearBase();
        puertoDeMetricas = puertoLibre();
        List<String> argumentos = argumentos();
        argumentos.add("--server.port=" + puertoDeMetricas);
        argumentos.add("--management.server.port=" + puertoDeMetricas);
        contexto = new SpringApplicationBuilder(Aplicacion.class)
                .initializers(SinClasesDePrueba::en)
                .run(argumentos.toArray(String[]::new));
    }

    /** detener cierra el monolito y los servidores */
    @AfterAll
    static void detener() {
        contexto.close();
        pagos.shutdownNow();
        inventario.shutdownNow();
    }

    /** cerrarHilos detiene los hilos que la prueba haya usado */
    @AfterEach
    void cerrarHilos() {
        hilos.shutdownNow();
    }

    /** reiniciar deja los dos servidores fallando como caídos, y los circuitos cerrados */
    @BeforeEach
    void reiniciar() {
        AL_COBRAR.set(salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException()));
        AL_CONSULTAR.set(salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException()));
        AL_REVERTIR.set(salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException()));
        AL_CONFIRMAR.set(salida -> salida.onError(Status.UNAVAILABLE.asRuntimeException()));
        CircuitBreakerRegistry circuitos = contexto.getBean(CircuitBreakerRegistry.class);
        circuitos.circuitBreaker("pagos").reset();
        circuitos.circuitBreaker("inventario").reset();
    }

    /** lasSeriesDeLosDosServiciosYElContadorAparecenAlArrancar verifica los nombres, etiquetas y valores iniciales */
    @Test
    void lasSeriesDeLosDosServiciosYElContadorAparecenAlArrancar() throws Exception {
        String texto = metricas();

        for (String servicio : List.of("pagos", "inventario")) {
            double cupo = servicio.equals("pagos") ? 1.0 : 10.0;
            assertEquals(cupo, valor(texto, "resilience4j_bulkhead_available_concurrent_calls", servicio), servicio);
            assertEquals(cupo, valor(texto, "resilience4j_bulkhead_max_allowed_concurrent_calls", servicio), servicio);
            assertEquals(1.0, valor(texto, "resilience4j_circuitbreaker_state", servicio, "state", "closed"));
            assertEquals(0.0, valor(texto, "resilience4j_circuitbreaker_state", servicio, "state", "open"));
            for (String clase : List.of("successful", "failed", "ignored")) {
                valor(texto, "resilience4j_circuitbreaker_calls_seconds_count", servicio, "kind", clase);
            }
            valor(texto, "resilience4j_circuitbreaker_not_permitted_calls_total", servicio, "kind", "not_permitted");
            valor(texto, "resilience4j_circuitbreaker_failure_rate", servicio);
            for (String clase : List.of("successful_without_retry", "successful_with_retry",
                    "failed_without_retry", "failed_with_retry")) {
                valor(texto, "resilience4j_retry_calls_total", servicio, "kind", clase);
            }
            valor(texto, "ticketera_resiliencia_bulkhead_rechazos_total", servicio);
        }
    }

    /** lasSeriesNoLlevanEtiquetasDeAltaCardinalidad verifica que solo hay el nombre del servicio y las de la librería */
    @Test
    void lasSeriesNoLlevanEtiquetasDeAltaCardinalidad() throws Exception {
        List<Serie> series = series(metricas()).stream()
                .filter(serie -> serie.nombre().startsWith("resilience4j_")
                        || serie.nombre().startsWith("ticketera_resiliencia_bulkhead"))
                .toList();

        assertTrue(series.size() > 40, "series de resiliencia: " + series.size());
        for (Serie serie : series) {
            assertTrue(Set.of("name", "kind", "state").containsAll(serie.etiquetas().keySet()), serie.toString());
            assertTrue(Set.of("pagos", "inventario").contains(serie.etiquetas().get("name")), serie.toString());
        }
    }

    /** unaFallaDePagosMueveLasLlamadasFallidasYElReintentoSinTocarInventario verifica los dos intentos y su reintento */
    @Test
    void unaFallaDePagosMueveLasLlamadasFallidasYElReintentoSinTocarInventario() throws Exception {
        String antes = metricas();

        assertThrows(PagosSinRespuesta.class, () -> contexto.getBean(CobrosDePagos.class).cobrar(orden()));

        String despues = metricas();
        assertEquals(2.0, diferencia(antes, despues, "resilience4j_circuitbreaker_calls_seconds_count", "pagos",
                "kind", "failed"));
        assertEquals(1.0, diferencia(antes, despues, "resilience4j_retry_calls_total", "pagos",
                "kind", "failed_with_retry"));
        assertEquals(2.0, valor(despues, "resilience4j_circuitbreaker_buffered_calls", "pagos", "kind", "failed"));
        assertEquals(0.0, diferencia(antes, despues, "resilience4j_circuitbreaker_calls_seconds_count", "inventario",
                "kind", "failed"));
        assertEquals(0.0, diferencia(antes, despues, "resilience4j_retry_calls_total", "inventario",
                "kind", "failed_with_retry"));
        assertEquals(1.0, valor(despues, "resilience4j_circuitbreaker_state", "pagos", "state", "closed"));
    }

    /** unaRecuperacionDeInventarioSeVeComoExitosaConReintento verifica la falla y el éxito de los dos intentos */
    @Test
    void unaRecuperacionDeInventarioSeVeComoExitosaConReintento() throws Exception {
        AtomicReference<Boolean> primera = new AtomicReference<>(true);
        AL_CONFIRMAR.set(salida -> {
            if (primera.getAndSet(false)) {
                salida.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            salida.onNext(ConfirmarReservaResponse.newBuilder()
                    .setResultado(ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA).build());
            salida.onCompleted();
        });
        String antes = metricas();

        assertEquals(Confirmacion.CONFIRMADA,
                contexto.getBean(ReservasDeInventario.class).confirmar(UUID.randomUUID(), UUID.randomUUID()));

        String despues = metricas();
        assertEquals(1.0, diferencia(antes, despues, "resilience4j_circuitbreaker_calls_seconds_count", "inventario",
                "kind", "failed"));
        assertEquals(1.0, diferencia(antes, despues, "resilience4j_circuitbreaker_calls_seconds_count", "inventario",
                "kind", "successful"));
        assertEquals(1.0, diferencia(antes, despues, "resilience4j_retry_calls_total", "inventario",
                "kind", "successful_with_retry"));
        assertEquals(0.0, diferencia(antes, despues, "resilience4j_retry_calls_total", "pagos",
                "kind", "successful_with_retry"));
    }

    /** abrirElCircuitoSeVeEnElEstadoYLasLlamadasRechazadas verifica el estado abierto y el rechazo sin llamar */
    @Test
    void abrirElCircuitoSeVeEnElEstadoYLasLlamadasRechazadas() throws Exception {
        String antes = metricas();
        for (int i = 0; i < 2; i++) {
            assertThrows(PagosSinRespuesta.class, () -> contexto.getBean(CobrosDePagos.class).cobrar(orden()));
        }

        String abierto = metricas();
        assertEquals(1.0, valor(abierto, "resilience4j_circuitbreaker_state", "pagos", "state", "open"));
        assertEquals(0.0, valor(abierto, "resilience4j_circuitbreaker_state", "pagos", "state", "closed"));
        assertEquals(1.0, valor(abierto, "resilience4j_circuitbreaker_state", "inventario", "state", "closed"));
        assertEquals(4.0, diferencia(antes, abierto, "resilience4j_circuitbreaker_calls_seconds_count", "pagos",
                "kind", "failed"));

        assertThrows(PagosSinRespuesta.class, () -> contexto.getBean(CobrosDePagos.class).cobrar(orden()));

        String rechazado = metricas();
        assertEquals(1.0, diferencia(abierto, rechazado, "resilience4j_circuitbreaker_not_permitted_calls_total",
                "pagos", "kind", "not_permitted"));
        assertEquals(0.0, diferencia(abierto, rechazado, "resilience4j_circuitbreaker_calls_seconds_count", "pagos",
                "kind", "failed"));
    }

    /** unResultadoDeNegocioSeVeComoExitosoParaElCircuitoYNoAbreElCircuito verifica su cuenta en circuito y reintento */
    @Test
    void unResultadoDeNegocioSeVeComoExitosoParaElCircuitoYNoAbreElCircuito() throws Exception {
        AL_REVERTIR.set(salida -> {
            salida.onNext(RevertirPagoResponse.newBuilder()
                    .setResultado(ResultadoReversion.RESULTADO_REVERSION_SIN_PAGO_APROBADO).build());
            salida.onCompleted();
        });
        String antes = metricas();

        for (int i = 0; i < 6; i++) {
            assertThrows(ReversionSinPago.class, () -> contexto.getBean(CobrosDePagos.class).revertir(UUID.randomUUID()));
        }

        String despues = metricas();
        assertEquals(6.0, diferencia(antes, despues, "resilience4j_circuitbreaker_calls_seconds_count", "pagos",
                "kind", "successful"));
        assertEquals(6.0, diferencia(antes, despues, "resilience4j_retry_calls_total", "pagos",
                "kind", "failed_without_retry"));
        assertEquals(0.0, diferencia(antes, despues, "resilience4j_circuitbreaker_calls_seconds_count", "pagos",
                "kind", "failed"));
        assertEquals(1.0, valor(despues, "resilience4j_circuitbreaker_state", "pagos", "state", "closed"));
    }

    /** elBulkheadLlenoBajaLosCuposLibresYSumaElRechazo verifica el contador que la librería no publica */
    @Test
    void elBulkheadLlenoBajaLosCuposLibresYSumaElRechazo() throws Exception {
        CountDownLatch dentro = new CountDownLatch(1);
        CountDownLatch soltar = new CountDownLatch(1);
        AL_COBRAR.set(salida -> {
            dentro.countDown();
            esperar(soltar);
            salida.onNext(CobrarOrdenResponse.newBuilder().setCreado(true).setPago(Pago.newBuilder()
                    .setPagoId(UUID.randomUUID().toString()).setEstado(EstadoPago.ESTADO_PAGO_APROBADO)).build());
            salida.onCompleted();
        });
        String antes = metricas();
        Future<?> ocupada = hilos.submit(() -> contexto.getBean(CobrosDePagos.class).cobrar(orden()));
        assertTrue(dentro.await(5, TimeUnit.SECONDS));

        PagosSinRespuesta rechazada = assertThrows(PagosSinRespuesta.class,
                () -> contexto.getBean(CobrosDePagos.class).cobrar(orden()));

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, rechazada.codigo());
        String lleno = metricas();
        assertEquals(0.0, valor(lleno, "resilience4j_bulkhead_available_concurrent_calls", "pagos"));
        assertEquals(1.0, valor(lleno, "resilience4j_bulkhead_max_allowed_concurrent_calls", "pagos"));
        assertEquals(1.0, diferencia(antes, lleno, "ticketera_resiliencia_bulkhead_rechazos_total", "pagos"));
        assertEquals(0.0, diferencia(antes, lleno, "ticketera_resiliencia_bulkhead_rechazos_total", "inventario"));
        ProteccionDeLlamadas proteccion = contexto.getBean("proteccionDePagos", ProteccionDeLlamadas.class);
        assertEquals((double) proteccion.rechazosDelBulkhead(),
                valor(lleno, "ticketera_resiliencia_bulkhead_rechazos_total", "pagos"));
        soltar.countDown();
        ocupada.get(5, TimeUnit.SECONDS);
        assertEquals(1.0, valor(metricas(), "resilience4j_bulkhead_available_concurrent_calls", "pagos"));
    }

    /** orden arma una orden de prueba con un monto cualquiera */
    private static Orden orden() {
        return Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1",
                new Dinero("GTQ", 80_000), Instant.ofEpochSecond(1_800_000_600L),
                Instant.ofEpochSecond(1_800_000_000L));
    }

    /** argumentos arma los de arranque, sin el puerto HTTP: los dos destinos por grpc, circuitos cortos y tareas apagadas */
    private static List<String> argumentos() {
        return new ArrayList<>(List.of(
                "--POSTGRES_HOST=" + POSTGRES.getHost(),
                "--POSTGRES_PUERTO=" + POSTGRES.getMappedPort(5432),
                "--POSTGRES_BASE=" + BASE,
                "--POSTGRES_USUARIO=" + POSTGRES.getUsername(),
                "--POSTGRES_CONTRASENA=" + POSTGRES.getPassword(),
                "--spring.grpc.server.port=0",
                "--spring.data.redis.port=1",
                "--ticketera.eventos.intervalo=200ms",
                "--ticketera.eventos.tiempo-envio=1s",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1",
                "--ticketera.inventario.destino=grpc",
                "--ticketera.inventario.grpc.direccion=dns:///127.0.0.1:" + inventario.getPort(),
                "--ticketera.pagos.destino=grpc",
                "--ticketera.pagos.grpc.direccion=dns:///127.0.0.1:" + pagos.getPort(),
                "--ticketera.pagos.grpc.plazo-cobrar=10s",
                "--ticketera.ordenes.saga.intervalo-cobros=PT1H",
                "--ticketera.ordenes.saga.intervalo-recuperacion=PT1H",
                "--ticketera.resiliencia.pagos.espera-inicial=10ms",
                "--ticketera.resiliencia.pagos.ventana=4",
                "--ticketera.resiliencia.pagos.minimo-llamadas=4",
                "--ticketera.resiliencia.pagos.espera-abierto=10m",
                "--ticketera.resiliencia.pagos.concurrentes=1",
                "--ticketera.resiliencia.inventario.espera-inicial=10ms",
                "--ticketera.resiliencia.inventario.espera-abierto=10m"));
    }

    /** puertoLibre devuelve un puerto local que estaba sin usar al pedirlo */
    private static int puertoLibre() throws IOException {
        try (ServerSocket libre = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return libre.getLocalPort();
        }
    }

    /** crearBase crea la base lógica con los esquemas de los módulos */
    private static void crearBase() throws SQLException {
        try (Connection conexion = conexion(POSTGRES.getDatabaseName());
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE DATABASE " + BASE);
        }
        try (Connection conexion = conexion(BASE); Statement sentencia = conexion.createStatement()) {
            for (String modulo : ModulosDePersistencia.NOMBRES) {
                sentencia.execute("CREATE SCHEMA " + modulo);
            }
        }
    }

    /** conexion abre una conexión directa a una base del contenedor */
    private static Connection conexion(String base) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(5432) + "/" + base, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** metricas lee la salida de Prometheus del puerto de gestión */
    private static String metricas() throws IOException, InterruptedException {
        HttpRequest peticion = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + puertoDeMetricas + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(10))
                .build();
        HttpResponse<String> respuesta = HTTP.send(peticion, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, respuesta.statusCode());
        return respuesta.body();
    }

    /** series separa las líneas con etiquetas de la salida de Prometheus */
    private static List<Serie> series(String texto) {
        List<Serie> series = new ArrayList<>();
        for (String linea : texto.split("\n")) {
            Matcher serie = SERIE.matcher(linea);
            if (serie.matches()) {
                Map<String, String> etiquetas = new LinkedHashMap<>();
                Matcher etiqueta = ETIQUETA.matcher(serie.group(2));
                while (etiqueta.find()) {
                    etiquetas.put(etiqueta.group(1), etiqueta.group(2));
                }
                series.add(new Serie(serie.group(1), etiquetas, Double.parseDouble(serie.group(3))));
            }
        }
        return series;
    }

    /** valor devuelve la serie con el nombre, el servicio y las etiquetas extra indicadas, o falla si no existe */
    private static double valor(String texto, String nombre, String servicio, String... extra) {
        for (Serie serie : series(texto)) {
            if (serie.nombre().equals(nombre) && servicio.equals(serie.etiquetas().get("name"))
                    && coincide(serie, extra)) {
                return serie.valor();
            }
        }
        return fail("no hay la serie " + nombre + " de " + servicio + " " + List.of(extra));
    }

    /** coincide indica si la serie tiene cada par de etiquetas pedido */
    private static boolean coincide(Serie serie, String[] extra) {
        for (int i = 0; i < extra.length; i += 2) {
            if (!extra[i + 1].equals(serie.etiquetas().get(extra[i]))) {
                return false;
            }
        }
        return true;
    }

    /** diferencia devuelve cuánto cambió una serie entre dos lecturas */
    private static double diferencia(String antes, String despues, String nombre, String servicio, String... extra) {
        return valor(despues, nombre, servicio, extra) - valor(antes, nombre, servicio, extra);
    }

    /** esperar bloquea hasta que se libere el cierre o venza el límite de la prueba */
    private static void esperar(CountDownLatch cierre) {
        try {
            cierre.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrumpido) {
            Thread.currentThread().interrupt();
        }
    }

    /** PagosFalso responde lo que digan las referencias de la prueba */
    private static final class PagosFalso extends PagosServiceGrpc.PagosServiceImplBase {

        /** cobrarOrden responde lo que diga AL_COBRAR */
        @Override
        public void cobrarOrden(CobrarOrdenRequest peticion, StreamObserver<CobrarOrdenResponse> salida) {
            AL_COBRAR.get().accept(salida);
        }

        /** consultarPago responde lo que diga AL_CONSULTAR */
        @Override
        public void consultarPago(ConsultarPagoRequest peticion, StreamObserver<ConsultarPagoResponse> salida) {
            AL_CONSULTAR.get().accept(salida);
        }

        /** revertirPago responde lo que diga AL_REVERTIR */
        @Override
        public void revertirPago(RevertirPagoRequest peticion, StreamObserver<RevertirPagoResponse> salida) {
            AL_REVERTIR.get().accept(salida);
        }
    }

    /** InventarioFalso responde lo que diga la referencia de la prueba */
    private static final class InventarioFalso extends InventarioInternoServiceGrpc.InventarioInternoServiceImplBase {

        /** confirmarReserva responde lo que diga AL_CONFIRMAR */
        @Override
        public void confirmarReserva(ConfirmarReservaRequest peticion, StreamObserver<ConfirmarReservaResponse> salida) {
            AL_CONFIRMAR.get().accept(salida);
        }
    }
}
