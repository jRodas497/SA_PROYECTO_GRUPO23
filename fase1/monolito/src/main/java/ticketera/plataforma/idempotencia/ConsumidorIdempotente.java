package ticketera.plataforma.idempotencia;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Deduplica eventos por consumidor y eventId con Redis.
 *
 * <ol>
 *   <li>Reclama la clave como EN_PROCESO con un TTL corto. Si el proceso muere, el reclamo caduca y el evento se reentrega.</li>
 *   <li>Ejecuta el efecto.</li>
 *   <li>Solo si terminó bien, marca la clave como PROCESADO con un TTL largo.</li>
 * </ol>
 *
 * <p><b>Redis es un atajo, no la garantía.</b> Si está caído o vacío, el efecto se ejecuta igual. Por eso todo efecto
 * que pase por aquí tiene que ser idempotente en PostgreSQL (una restricción única o una transición condicional).
 */
public class ConsumidorIdempotente {

    public enum Resultado { PROCESADO, DUPLICADO }

    private static final Logger LOG = LoggerFactory.getLogger(ConsumidorIdempotente.class);

    private static final String PREFIJO = "ticketera:idem:";
    private static final String EN_PROCESO = "EN_PROCESO:";
    private static final String PROCESADO = "PROCESADO";

    /** SOLTAR borra el reclamo solo si sigue siendo el propio, de forma atómica */
    private static final RedisScript<Long> SOLTAR = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redis;
    private final Duration ttlEnProceso;
    private final Duration ttlProcesado;

    public ConsumidorIdempotente(StringRedisTemplate redis, Duration ttlEnProceso, Duration ttlProcesado) {
        this.redis = redis;
        this.ttlEnProceso = ttlEnProceso;
        this.ttlProcesado = ttlProcesado;
    }

    /**
     * Ejecuta el efecto si el evento no se ha procesado antes.
     *
     * @param consumidor nombre estable de quien consume, por ejemplo "ordenes"; cada uno deduplica por separado
     * @param eventId el eventId del mensaje
     * @param efecto trabajo idempotente; si lanza una excepción, el evento queda libre para reintentarse
     * @throws EventoEnProcesoException si otro hilo lo está procesando; no se debe confirmar el offset
     */
    public Resultado procesar(String consumidor, String eventId, Runnable efecto) {
        if (consumidor == null || consumidor.isBlank() || eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("consumidor y eventId son obligatorios");
        }
        String clave = PREFIJO + consumidor + ":" + eventId;
        String reclamo = EN_PROCESO + UUID.randomUUID();

        boolean reclamado;
        try {
            reclamado = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(clave, reclamo, ttlEnProceso));
            if (!reclamado) {
                if (PROCESADO.equals(redis.opsForValue().get(clave))) {
                    registrar(consumidor, eventId, "DUPLICADO");
                    return Resultado.DUPLICADO;
                }
                registrar(consumidor, eventId, "EN_PROCESO");
                throw new EventoEnProcesoException(consumidor, eventId);
            }
        } catch (DataAccessException caido) {
            LOG.atWarn().addKeyValue("modulo", consumidor).addKeyValue("eventId", eventId)
                    .addKeyValue("resultado", "REDIS_NO_DISPONIBLE").addKeyValue("causa", caido.getClass().getSimpleName())
                    .log("Sin Redis: se procesa y la base de datos evita el efecto duplicado");
            efecto.run();
            return Resultado.PROCESADO;
        }

        try {
            efecto.run();
        } catch (RuntimeException | Error falla) {
            soltar(clave, reclamo, consumidor, eventId);
            throw falla;
        }
        marcar(clave, consumidor, eventId);
        registrar(consumidor, eventId, "PROCESADO");
        return Resultado.PROCESADO;
    }

    /** marcar deja el evento como terminado; si falla, una reentrega repetirá el efecto, que es idempotente */
    private void marcar(String clave, String consumidor, String eventId) {
        try {
            redis.opsForValue().set(clave, PROCESADO, ttlProcesado);
        } catch (DataAccessException caido) {
            LOG.atWarn().addKeyValue("modulo", consumidor).addKeyValue("eventId", eventId)
                    .addKeyValue("resultado", "SIN_MARCA").log("El efecto se aplicó pero Redis no guardó la marca");
        }
    }

    /** soltar libera el reclamo para que el reintento no espere a que caduque */
    private void soltar(String clave, String reclamo, String consumidor, String eventId) {
        try {
            redis.execute(SOLTAR, List.of(clave), reclamo);
        } catch (DataAccessException caido) {
            LOG.atWarn().addKeyValue("modulo", consumidor).addKeyValue("eventId", eventId)
                    .addKeyValue("resultado", "RECLAMO_SIN_SOLTAR").log("El reclamo caducará solo");
        }
    }

    private static void registrar(String consumidor, String eventId, String resultado) {
        LOG.atInfo().addKeyValue("modulo", consumidor).addKeyValue("eventId", eventId)
                .addKeyValue("resultado", resultado).log("Evento revisado");
    }
}
