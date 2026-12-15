package ticketera.plataforma.idempotencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ticketera.plataforma.idempotencia.ConsumidorIdempotente.Resultado;

/** Semántica de la deduplicación contra un Redis real */
@Testcontainers(disabledWithoutDocker = true)
class ConsumidorIdempotenteTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.12.2-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory conexion;
    private static StringRedisTemplate redis;

    private final AtomicInteger efectos = new AtomicInteger();
    private ConsumidorIdempotente consumidor;

    @BeforeAll
    static void conectar() {
        conexion = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        conexion.afterPropertiesSet();
        conexion.start();
        redis = new StringRedisTemplate(conexion);
    }

    @AfterAll
    static void desconectar() {
        conexion.destroy();
    }

    @BeforeEach
    void limpiar() {
        try (var c = conexion.getConnection()) {
            c.serverCommands().flushAll();
        }
        consumidor = new ConsumidorIdempotente(redis, Duration.ofSeconds(30), Duration.ofDays(7));
    }

    @Test
    void elSegundoEnvioEsDuplicadoYNoRepiteElEfecto() {
        assertEquals(Resultado.PROCESADO, consumidor.procesar("ordenes", "e1", efectos::incrementAndGet));
        assertEquals(Resultado.DUPLICADO, consumidor.procesar("ordenes", "e1", efectos::incrementAndGet));
        assertEquals(1, efectos.get());
    }

    @Test
    void cadaConsumidorDeduplicaPorSeparado() {
        consumidor.procesar("ordenes", "e1", efectos::incrementAndGet);
        consumidor.procesar("notificaciones", "e1", efectos::incrementAndGet);

        assertEquals(2, efectos.get());
    }

    @Test
    void siElEfectoFallaElEventoSePuedeReintentarDeInmediato() {
        assertThrows(IllegalStateException.class, () -> consumidor.procesar("ordenes", "e1", () -> {
            throw new IllegalStateException("fallo del efecto");
        }));

        assertEquals(Resultado.PROCESADO, consumidor.procesar("ordenes", "e1", efectos::incrementAndGet));
        assertEquals(1, efectos.get());
    }

    @Test
    void mientrasOtroLoProcesaNoSeDaPorHecho() {
        consumidor.procesar("ordenes", "e1", () -> assertThrows(EventoEnProcesoException.class,
                () -> consumidor.procesar("ordenes", "e1", efectos::incrementAndGet)));

        assertEquals(0, efectos.get());
    }

    @Test
    void unReclamoAbandonadoCaducaYElEventoSeRecupera() throws InterruptedException {
        redis.opsForValue().set("ticketera:idem:ordenes:e1", "EN_PROCESO:proceso-muerto", Duration.ofMillis(200));
        assertThrows(EventoEnProcesoException.class,
                () -> consumidor.procesar("ordenes", "e1", efectos::incrementAndGet));

        Thread.sleep(400);

        assertEquals(Resultado.PROCESADO, consumidor.procesar("ordenes", "e1", efectos::incrementAndGet));
    }

    @Test
    void laMarcaDeProcesadoDuraElTtlLargo() {
        consumidor.procesar("ordenes", "e1", efectos::incrementAndGet);

        Long segundos = redis.getExpire("ticketera:idem:ordenes:e1");

        assertTrue(segundos > Duration.ofDays(6).toSeconds(), "ttl=" + segundos);
    }
}
