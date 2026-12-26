package ticketera.plataforma.outbox;

import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.TopicNameStrategy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import ticketera.plataforma.observabilidad.CorrelacionKafka;
import ticketera.plataforma.observabilidad.TrazasW3C;

/** ProductorKafkaAvro publica en Kafka con el serializador Avro de Confluent y el esquema ya registrado */
public final class ProductorKafkaAvro implements ProductorDeEventos {

    /** CABECERA_DEL_EVENTO es el header que repite el eventId para deduplicar sin leer el valor */
    static final String CABECERA_DEL_EVENTO = "eventId";

    private final Supplier<Producer<String, Object>> fabrica;
    private final Duration tiempoEnvio;
    private Producer<String, Object> productor;

    /** ProductorKafkaAvro recibe cómo crear el productor, que no se crea hasta el primer envío */
    ProductorKafkaAvro(Supplier<Producer<String, Object>> fabrica, Duration tiempoEnvio) {
        this.fabrica = fabrica;
        this.tiempoEnvio = tiempoEnvio;
    }

    /** conectadoA crea el productor real con las propiedades configuradas */
    public static ProductorKafkaAvro conectadoA(PropiedadesDeEventos propiedades) {
        return new ProductorKafkaAvro(() -> new KafkaProducer<>(configuracion(propiedades)), propiedades.tiempoEnvio());
    }

    /** configuracion fija entrega idempotente, tiempos cortos y el último esquema registrado en <tópico>-value */
    static Map<String, Object> configuracion(PropiedadesDeEventos propiedades) {
        int espera = Math.toIntExact(propiedades.tiempoEnvio().toMillis());
        Map<String, Object> valores = new HashMap<>();
        valores.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, propiedades.servidores());
        valores.put(ProducerConfig.CLIENT_ID_CONFIG, "ticketera-relay");
        valores.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        valores.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class);
        valores.put(ProducerConfig.ACKS_CONFIG, "all");
        valores.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        valores.put(ProducerConfig.LINGER_MS_CONFIG, 0);
        valores.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, espera);
        valores.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, espera);
        valores.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, espera * 3 / 5);
        valores.put(ProducerConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG, espera);
        valores.put(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, propiedades.registroUrl());
        valores.put(AbstractKafkaSchemaSerDeConfig.AUTO_REGISTER_SCHEMAS, false);
        valores.put(AbstractKafkaSchemaSerDeConfig.USE_LATEST_VERSION, true);
        valores.put(AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, TopicNameStrategy.class);
        valores.put(AbstractKafkaSchemaSerDeConfig.HTTP_CONNECT_TIMEOUT_MS, espera / 2);
        valores.put(AbstractKafkaSchemaSerDeConfig.HTTP_READ_TIMEOUT_MS, espera / 2);
        valores.put(AbstractKafkaSchemaSerDeConfig.MAX_RETRIES_CONFIG, 0);
        return valores;
    }

    /**
     * enviar publica con la clave de la fila, la correlación y el traceparent del span de envío en curso, y espera la
     * confirmación como máximo el tiempo de envío
     */
    @Override
    public synchronized Confirmacion enviar(EventoPendiente evento, GenericRecord registro, String correlacion) {
        try {
            if (productor == null) {
                productor = fabrica.get();
            }
            ProducerRecord<String, Object> mensaje = new ProducerRecord<>(evento.topico(), evento.clave(), registro);
            CorrelacionKafka.escribir(mensaje.headers(), correlacion);
            TrazasW3C.escribir(mensaje.headers());
            mensaje.headers().add(CABECERA_DEL_EVENTO, evento.id().toString().getBytes(StandardCharsets.UTF_8));
            RecordMetadata guardado = productor.send(mensaje).get(tiempoEnvio.toMillis(), TimeUnit.MILLISECONDS);
            return new Confirmacion(guardado.partition(), guardado.offset());
        } catch (InterruptedException falla) {
            Thread.currentThread().interrupt();
            throw new FalloDeEnvio(falla);
        } catch (ExecutionException falla) {
            throw new FalloDeEnvio(falla.getCause());
        } catch (TimeoutException | RuntimeException falla) {
            throw new FalloDeEnvio(falla);
        }
    }

    /** close entrega lo que quede en memoria y cierra el productor si llegó a crearse */
    @Override
    public synchronized void close() {
        if (productor != null) {
            productor.flush();
            productor.close(tiempoEnvio);
            productor = null;
        }
    }
}
