package ticketera.plataforma.eventos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.notificaciones.adaptador.persistencia.BoletosJdbc;
import ticketera.notificaciones.adaptador.persistencia.OutboxJdbc;
import ticketera.notificaciones.adaptador.persistencia.TransaccionesJdbc;
import ticketera.notificaciones.adaptador.qr.GeneradorQrZxing;
import ticketera.notificaciones.aplicacion.EmitirBoleto;
import ticketera.notificaciones.aplicacion.EmitirBoleto.CompraConfirmada;
import ticketera.notificaciones.dominio.ErrorNotificaciones;
import ticketera.plataforma.configuracion.MigracionesPorModulo;
import ticketera.plataforma.idempotencia.ConsumidorIdempotente;
import ticketera.plataforma.idempotencia.ConsumidorIdempotente.Resultado;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.CorrelacionKafka;

/**
 * Prueba de eventos duplicados con Kafka, Redis y PostgreSQL reales: el mismo evento entregado varias veces, con Redis
 * lleno, vacío o caído, deja exactamente un boleto y un BoletoEmitido en la Outbox.
 *
 * <p>El consumidor de la prueba hace de orquestador: recibe una compra confirmada y llama a EmitirBoleto.
 */
@Testcontainers(disabledWithoutDocker = true)
class EventosDuplicadosTest {

    private static final String TOPICO = "prueba-compra-confirmada";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.12.2-alpine").withExposedPorts(6379);

    private static JdbcClient jdbc;
    private static EmitirBoleto emitir;
    private static LettuceConnectionFactory conexion;
    private static StringRedisTemplate redis;
    private static ConsumidorIdempotente idempotente;

    @BeforeAll
    static void preparar() {
        var base = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = JdbcClient.create(base);
        jdbc.sql("CREATE SCHEMA notificaciones").update();
        new MigracionesPorModulo(List.of("notificaciones")).migrar(base);
        emitir = new EmitirBoleto(new BoletosJdbc(jdbc), new OutboxJdbc(jdbc, Correlacion::actual),
                new GeneradorQrZxing(), new TransaccionesJdbc(new DataSourceTransactionManager(base)), Clock.systemUTC());

        var cliente = LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500)).build();
        conexion = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)), cliente);
        conexion.afterPropertiesSet();
        conexion.start();
        redis = new StringRedisTemplate(conexion);
        idempotente = new ConsumidorIdempotente(redis, Duration.ofSeconds(30), Duration.ofDays(7));
    }

    @AfterAll
    static void cerrar() {
        conexion.destroy();
    }

    @BeforeEach
    void limpiar() {
        jdbc.sql("TRUNCATE notificaciones.boletos, notificaciones.outbox").update();
        vaciarRedis();
    }

    @Test
    void elMismoEventoPorKafkaDosVecesYOtraConRedisVacioEmiteUnSoloBoleto() throws Exception {
        String eventId = UUID.randomUUID().toString();
        CompraConfirmada compra = compra("A-1");
        publicar(eventId, compra, "flujo-de-prueba-1");
        publicar(eventId, compra, "flujo-de-prueba-1");

        List<ConsumerRecord<String, String>> entregas = consumir(2);
        assertEquals(List.of(Resultado.PROCESADO, Resultado.DUPLICADO), entregas.stream().map(this::atender).toList());
        verificarUnSoloBoleto();
        assertEquals("flujo-de-prueba-1",
                jdbc.sql("SELECT correlation_id FROM notificaciones.outbox").query(String.class).single(),
                "el id de correlación pasa del header de Kafka a la Outbox");

        vaciarRedis();
        // Un grupo nuevo vuelve a leer desde el principio: es una reentrega real de los mismos mensajes
        List<Resultado> reentregas = consumir(2).stream().map(this::atender).toList();

        assertEquals(List.of(Resultado.PROCESADO, Resultado.DUPLICADO), reentregas,
                "sin la marca en Redis el efecto se repite, pero PostgreSQL no lo duplica");
        verificarUnSoloBoleto();
    }

    @Test
    void conRedisCaidoElDuplicadoTampocoCreaOtroBoleto() {
        var fabrica = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 1),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(300)).build());
        fabrica.afterPropertiesSet();
        fabrica.start();
        try {
            var sinRedis = new ConsumidorIdempotente(new StringRedisTemplate(fabrica),
                    Duration.ofSeconds(30), Duration.ofDays(7));
            CompraConfirmada compra = compra("A-2");

            sinRedis.procesar("prueba", "evento-1", () -> emitir.ejecutar(compra));
            sinRedis.procesar("prueba", "evento-1", () -> emitir.ejecutar(compra));

            verificarUnSoloBoleto();
        } finally {
            fabrica.destroy();
        }
    }

    @Test
    void veinteTrabajadoresALaVezSinRedisDeduplicandoEmitenUnSoloBoleto() throws Exception {
        CompraConfirmada compra = compra("A-3");
        var salida = new CountDownLatch(1);
        try (var hilos = Executors.newFixedThreadPool(20)) {
            List<Future<Boolean>> tareas = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                tareas.add(hilos.submit(() -> {
                    salida.await();
                    return emitir.ejecutar(compra).nuevo();
                }));
            }
            salida.countDown();
            int nuevos = 0;
            for (Future<Boolean> tarea : tareas) {
                nuevos += tarea.get() ? 1 : 0;
            }
            assertEquals(1, nuevos);
        }
        verificarUnSoloBoleto();
    }

    @Test
    void elMismoAsientoParaOtraOrdenSeRechazaYNoPublicaNada() {
        emitir.ejecutar(compra("A-4"));

        assertThrows(ErrorNotificaciones.class, () -> emitir.ejecutar(compra("A-4")));

        verificarUnSoloBoleto();
    }

    @Test
    void siLaOutboxFallaElBoletoNoQuedaGuardado() {
        jdbc.sql("ALTER TABLE notificaciones.outbox ADD CONSTRAINT falla_provocada CHECK (false) NOT VALID").update();
        try {
            assertThrows(RuntimeException.class, () -> emitir.ejecutar(compra("A-5")));
        } finally {
            jdbc.sql("ALTER TABLE notificaciones.outbox DROP CONSTRAINT falla_provocada").update();
        }

        assertEquals(0, contar("boletos"));
    }

    /** atender es lo que haría un consumidor real: abre la correlación, deduplica y aplica el efecto */
    private Resultado atender(ConsumerRecord<String, String> mensaje) {
        String[] partes = mensaje.value().split("\\|");
        var compra = new CompraConfirmada(UUID.fromString(partes[1]), UUID.fromString(partes[2]), partes[3], partes[4],
                partes[5]);
        try (var ambito = CorrelacionKafka.abrir(mensaje.headers())) {
            return idempotente.procesar("prueba", partes[0], () -> emitir.ejecutar(compra));
        }
    }

    private static void publicar(String eventId, CompraConfirmada c, String correlacion) throws Exception {
        try (var productor = new KafkaProducer<>(Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new StringSerializer(), new StringSerializer())) {
            var mensaje = new ProducerRecord<>(TOPICO, c.reservaId().toString(), String.join("|", eventId,
                    c.ordenId().toString(), c.reservaId().toString(), c.eventoId(), c.asientoId(), c.compradorId()));
            CorrelacionKafka.escribir(mensaje.headers(), correlacion);
            assertEquals(correlacion,
                    new String(mensaje.headers().lastHeader(Correlacion.CABECERA).value(), StandardCharsets.UTF_8));
            productor.send(mensaje).get();
        }
    }

    private static List<ConsumerRecord<String, String>> consumir(int esperados) {
        Map<String, Object> configuracion = Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "group.id", UUID.randomUUID().toString(), "auto.offset.reset", "earliest");
        try (var consumidor = new KafkaConsumer<>(configuracion, new StringDeserializer(), new StringDeserializer())) {
            consumidor.subscribe(List.of(TOPICO));
            List<ConsumerRecord<String, String>> recibidos = new ArrayList<>();
            long limite = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (recibidos.size() < esperados && System.nanoTime() < limite) {
                consumidor.poll(Duration.ofMillis(500)).forEach(recibidos::add);
            }
            assertEquals(esperados, recibidos.size());
            return recibidos;
        }
    }

    private static CompraConfirmada compra(String asiento) {
        return new CompraConfirmada(UUID.randomUUID(), UUID.randomUUID(), "evento-1", asiento, "comprador-1");
    }

    private static void vaciarRedis() {
        try (var c = conexion.getConnection()) {
            c.serverCommands().flushAll();
        }
    }

    private static void verificarUnSoloBoleto() {
        assertEquals(1, contar("boletos"));
        assertEquals(1, contar("outbox"));
    }

    private static int contar(String tabla) {
        return jdbc.sql("SELECT count(*) FROM notificaciones." + tabla).query(Integer.class).single();
    }
}
