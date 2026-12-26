package ticketera.ordenes.adaptador.kafka;

import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RecordDeserializationException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ticketera.plataforma.configuracion.PropiedadesDelConsumidorDeLaSaga;
import ticketera.plataforma.idempotencia.EventoEnProcesoException;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.CorrelacionKafka;
import ticketera.plataforma.observabilidad.TrazasW3C;
import ticketera.plataforma.outbox.PropiedadesDeEventos;

/**
 * ConsumidorDeLaSaga lee las respuestas que espera el orquestador (pago-aprobado, pago-rechazado y reserva-expirada)
 * en un hilo propio, con el grupo ordenes-saga.
 *
 * <ul>
 *   <li>El offset se confirma a mano y solo después de atender el evento: si el proceso cae antes, Kafka lo entrega
 *       otra vez (al menos una vez).</li>
 *   <li>Si un evento falla, no se confirma ni él ni los siguientes de su partición, y se vuelve a leer desde ahí. Así
 *       se respeta el orden de los eventos de una misma reserva, que comparten clave.</li>
 *   <li>Cada evento pasa por el deduplicador (Redis) con su eventId, y la Saga es idempotente en PostgreSQL por si
 *       Redis no está.</li>
 *   <li>El id de correlación del header queda abierto mientras se atiende, así los pasos y el boleto lo heredan.</li>
 *   <li>Si atender un lote ya tomó el presupuesto de tiempo, no se atiende ningún evento más: el lote se corta entre
 *       eventos, se confirma lo atendido y cada partición vuelve a su primer evento sin atender, así el siguiente poll
 *       llega antes de que Kafka dé por caído al consumidor.</li>
 * </ul>
 */
public class ConsumidorDeLaSaga {

    /** GRUPO es el consumer group de Kafka del orquestador */
    public static final String GRUPO = "ordenes-saga";

    /** CONSUMIDOR es el nombre con que se deduplica en Redis */
    static final String CONSUMIDOR = "ordenes";

    /** NOMBRE_METRICAS es el valor de la etiqueta name en las métricas del consumidor */
    static final String NOMBRE_METRICAS = "ordenes-saga";

    /** DURACION_DEL_LOTE es el nombre de la serie con lo que tarda en atenderse cada lote */
    static final String DURACION_DEL_LOTE = "ticketera.saga.consumidor.lote";

    /** LOTES_RECORTADOS es el nombre del contador de lotes que se cortaron al agotar el presupuesto */
    static final String LOTES_RECORTADOS = "ticketera.saga.consumidor.lotes.recortados";

    /** LOG registra cada evento atendido y las fallas, con el eventId y la correlación */
    private static final Logger LOG = LoggerFactory.getLogger(ConsumidorDeLaSaga.class);

    /** INSTRUMENTACION es el nombre con el que se registran los spans de consumo de la Saga */
    static final String INSTRUMENTACION = "ticketera.ordenes.saga";

    /** Deduplicador es ConsumidorIdempotente.procesar: ejecuta el efecto una vez por consumidor y eventId */
    @FunctionalInterface
    public interface Deduplicador {
        void procesar(String consumidor, String eventId, Runnable efecto);
    }

    /** Atencion aplica un evento y devuelve una descripción corta del resultado para el registro */
    @FunctionalInterface
    public interface Atencion {
        String atender(String topico, GenericRecord valor);
    }

    private final Supplier<Consumer<String, Object>> fabrica;
    private final Atencion atencion;
    private final Deduplicador deduplicador;
    private final Duration espera;
    private final Duration pausa;
    private final Duration presupuesto;
    private final Clock reloj;
    private final Timer duracionDelLote;
    private final Counter lotesRecortados;
    private final Tracer tracer;

    private volatile boolean activo;
    private volatile Consumer<String, Object> enUso;
    private Thread hilo;

    /**
     * @param espera cuánto espera cada poll
     * @param pausa cuánto espera antes de reintentar un evento que falló
     * @param presupuesto cuánto puede tardar la atención de un lote antes de cortarlo entre dos eventos
     * @param reloj de donde se toma el tiempo del lote
     * @param registro donde se publican la duración de los lotes y los lotes recortados
     */
    public ConsumidorDeLaSaga(Supplier<Consumer<String, Object>> fabrica, Atencion atencion,
            Deduplicador deduplicador, Duration espera, Duration pausa, Duration presupuesto, Clock reloj,
            MeterRegistry registro) {
        this(fabrica, atencion, deduplicador, espera, pausa, presupuesto, reloj, registro, OpenTelemetry.noop());
    }

    /** ConsumidorDeLaSaga recibe además el SDK con el que abre un span de consumo por cada evento */
    public ConsumidorDeLaSaga(Supplier<Consumer<String, Object>> fabrica, Atencion atencion,
            Deduplicador deduplicador, Duration espera, Duration pausa, Duration presupuesto, Clock reloj,
            MeterRegistry registro, OpenTelemetry openTelemetry) {
        this.tracer = openTelemetry.getTracer(INSTRUMENTACION);
        this.fabrica = fabrica;
        this.atencion = atencion;
        this.deduplicador = deduplicador;
        this.espera = espera;
        this.pausa = pausa;
        this.presupuesto = presupuesto;
        this.reloj = reloj;
        this.duracionDelLote = Timer.builder(DURACION_DEL_LOTE)
                .description("Tiempo que tarda en atenderse un lote de eventos de la Saga")
                .tag("name", NOMBRE_METRICAS)
                .serviceLevelObjectives(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(15),
                        Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(120),
                        Duration.ofSeconds(300))
                .register(registro);
        this.lotesRecortados = Counter.builder(LOTES_RECORTADOS)
                .description("Lotes que se cortaron porque la atención agotó el presupuesto de tiempo")
                .tag("name", NOMBRE_METRICAS)
                .register(registro);
    }

    /** conectadoA crea el consumidor contra el Kafka y el Schema Registry de ticketera.eventos, sin exportar trazas */
    public static ConsumidorDeLaSaga conectadoA(PropiedadesDeEventos propiedades,
            PropiedadesDelConsumidorDeLaSaga consumidor, MeterRegistry registro, Atencion atencion,
            Deduplicador deduplicador) {
        return conectadoA(propiedades, consumidor, registro, atencion, deduplicador, OpenTelemetry.noop());
    }

    /** conectadoA crea el consumidor contra el Kafka y el Schema Registry de ticketera.eventos con el SDK de trazas */
    public static ConsumidorDeLaSaga conectadoA(PropiedadesDeEventos propiedades,
            PropiedadesDelConsumidorDeLaSaga consumidor, MeterRegistry registro, Atencion atencion,
            Deduplicador deduplicador, OpenTelemetry openTelemetry) {
        return new ConsumidorDeLaSaga(() -> new KafkaConsumer<>(configuracion(propiedades, consumidor)), atencion,
                deduplicador, Duration.ofMillis(500), Duration.ofSeconds(1), consumidor.presupuestoPoll(),
                Clock.systemUTC(), registro, openTelemetry);
    }

    /**
     * configuracion lee Avro genérico, empieza desde el principio la primera vez, confirma a mano y fija cuántos
     * eventos trae cada poll y cuánto puede pasar entre dos polls
     */
    static Map<String, Object> configuracion(PropiedadesDeEventos propiedades,
            PropiedadesDelConsumidorDeLaSaga consumidor) {
        Map<String, Object> valores = new HashMap<>();
        valores.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, propiedades.servidores());
        valores.put(ConsumerConfig.GROUP_ID_CONFIG, GRUPO);
        valores.put(ConsumerConfig.CLIENT_ID_CONFIG, GRUPO);
        valores.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        valores.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        valores.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, consumidor.maxPollRegistros());
        valores.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, (int) consumidor.maxPollIntervalo().toMillis());
        valores.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        valores.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class);
        valores.put(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, propiedades.registroUrl());
        valores.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, false);
        return valores;
    }

    /** iniciar arranca el hilo del consumidor; Kafka puede no estar listo, el cliente se reconecta solo */
    public synchronized void iniciar() {
        if (hilo != null) {
            return;
        }
        activo = true;
        hilo = Thread.ofPlatform().name("ordenes-saga-kafka").daemon(true).start(this::ciclo);
    }

    /** detener despierta el poll, deja terminar el lote en curso y cierra el consumidor */
    public synchronized void detener() throws InterruptedException {
        activo = false;
        Consumer<String, Object> kafka = enUso;
        if (kafka != null) {
            kafka.wakeup();
        }
        if (hilo != null) {
            hilo.join(Duration.ofSeconds(10));
            hilo = null;
        }
    }

    /** ciclo lee lotes mientras el consumidor esté activo; si el cliente falla, lo recrea */
    private void ciclo() {
        while (activo) {
            try (Consumer<String, Object> kafka = fabrica.get()) {
                enUso = kafka;
                kafka.subscribe(EventosDeLaSaga.TOPICOS);
                while (activo) {
                    procesarLote(kafka);
                }
            } catch (WakeupException fin) {
                // detener() despertó el poll
            } catch (RuntimeException falla) {
                LOG.error("El consumidor de la Saga falló; se vuelve a crear", falla);
                dormir(Duration.ofSeconds(5));
            } finally {
                enUso = null;
            }
        }
    }

    /** procesarLote atiende un poll y confirma solo lo atendido; lo que falló se vuelve a leer en el siguiente */
    void procesarLote(Consumer<String, Object> kafka) {
        ConsumerRecords<String, Object> lote;
        try {
            lote = kafka.poll(espera);
        } catch (RecordDeserializationException ilegible) {
            // Un mensaje que no se puede leer nunca se podrá leer: se salta para no bloquear la partición
            LOG.atError().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "saga")
                    .addKeyValue("particion", ilegible.topicPartition().toString())
                    .addKeyValue("offset", ilegible.offset()).addKeyValue("resultado", "DESCARTADO")
                    .setCause(ilegible).log("Se salta un mensaje que no se puede deserializar");
            kafka.seek(ilegible.topicPartition(), ilegible.offset() + 1);
            return;
        }
        Instant inicio = reloj.instant();
        Map<TopicPartition, OffsetAndMetadata> atendidos = new HashMap<>();
        boolean reintentar = false;
        boolean recortado = false;
        int intentados = 0;
        for (TopicPartition particion : lote.partitions()) {
            for (ConsumerRecord<String, Object> mensaje : lote.records(particion)) {
                if (!recortado && intentados > 0 && presupuestoAgotado(inicio)) {
                    recortado = true;
                }
                if (recortado) {
                    kafka.seek(particion, mensaje.offset());
                    break;
                }
                intentados++;
                if (!atender(mensaje)) {
                    kafka.seek(particion, mensaje.offset());
                    reintentar = true;
                    break;
                }
                atendidos.put(particion, new OffsetAndMetadata(mensaje.offset() + 1));
            }
        }
        if (!atendidos.isEmpty()) {
            kafka.commitSync(atendidos);
        }
        if (!lote.isEmpty()) {
            duracionDelLote.record(Duration.between(inicio, reloj.instant()));
        }
        if (recortado) {
            lotesRecortados.increment();
        }
        if (reintentar) {
            dormir(pausa);
        }
    }

    /** presupuestoAgotado dice si la atención del lote ya tardó lo que permite el presupuesto */
    private boolean presupuestoAgotado(Instant inicio) {
        return Duration.between(inicio, reloj.instant()).compareTo(presupuesto) >= 0;
    }

    /**
     * atender abre el span de consumo como hijo del traceparent del mensaje, así lo que haga la Saga queda en la traza
     * de quien publicó el evento; devuelve false si hay que volver a intentarlo
     */
    private boolean atender(ConsumerRecord<String, Object> mensaje) {
        Span span = tracer.spanBuilder("process " + mensaje.topic())
                .setParent(TrazasW3C.leer(mensaje.headers()))
                .setSpanKind(SpanKind.CONSUMER)
                .setAttribute("messaging.system", "kafka")
                .setAttribute("messaging.operation.type", "process")
                .setAttribute("messaging.destination.name", mensaje.topic())
                .setAttribute("messaging.consumer.group.name", GRUPO)
                .setAttribute("messaging.destination.partition.id", String.valueOf(mensaje.partition()))
                .setAttribute("messaging.kafka.offset", mensaje.offset())
                .startSpan();
        try (Scope activo = span.makeCurrent()) {
            boolean atendido = atenderConCorrelacion(mensaje);
            if (!atendido) {
                span.setStatus(StatusCode.ERROR, "se volverá a leer");
            }
            return atendido;
        } finally {
            span.end();
        }
    }

    /** atenderConCorrelacion aplica un mensaje con su correlación; devuelve false si hay que volver a intentarlo */
    private boolean atenderConCorrelacion(ConsumerRecord<String, Object> mensaje) {
        try (Correlacion.Ambito ambito = CorrelacionKafka.abrir(mensaje.headers())) {
            String eventId = eventId(mensaje);
            if (!(mensaje.value() instanceof GenericRecord valor)) {
                LOG.atWarn().addKeyValue("modulo", "ordenes").addKeyValue("topico", mensaje.topic())
                        .addKeyValue("eventId", eventId).addKeyValue("resultado", "IGNORADO")
                        .log("Mensaje sin valor Avro en un tópico de la Saga");
                return true;
            }
            try {
                deduplicador.procesar(CONSUMIDOR, eventId, () -> {
                    String resultado = atencion.atender(mensaje.topic(), valor);
                    LOG.atInfo().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "saga")
                            .addKeyValue("topico", mensaje.topic()).addKeyValue("eventId", eventId)
                            .addKeyValue("resultado", resultado).log("Evento de la Saga atendido");
                });
                return true;
            } catch (EventoEnProcesoException ocupado) {
                return false;
            } catch (RuntimeException falla) {
                LOG.atError().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "saga")
                        .addKeyValue("topico", mensaje.topic()).addKeyValue("eventId", eventId)
                        .addKeyValue("resultado", "REINTENTO").setCause(falla)
                        .log("Falló un evento de la Saga; se volverá a leer");
                return false;
            }
        }
    }

    /** eventId toma el header que pone el publicador; si falta, el campo eventId del valor */
    private static String eventId(ConsumerRecord<String, Object> mensaje) {
        Header header = mensaje.headers().lastHeader("eventId");
        if (header != null && header.value() != null) {
            return new String(header.value(), StandardCharsets.UTF_8);
        }
        if (mensaje.value() instanceof GenericRecord valor && valor.get("eventId") != null) {
            return valor.get("eventId").toString();
        }
        return mensaje.topic() + "-" + mensaje.partition() + "-" + mensaje.offset();
    }

    private static void dormir(Duration duracion) {
        if (duracion.isZero()) {
            return;
        }
        try {
            Thread.sleep(duracion);
        } catch (InterruptedException interrumpido) {
            Thread.currentThread().interrupt();
        }
    }
}
