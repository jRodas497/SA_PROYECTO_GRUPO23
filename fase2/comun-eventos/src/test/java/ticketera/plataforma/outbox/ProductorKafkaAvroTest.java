package ticketera.plataforma.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.context.Scope;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ticketera.plataforma.eventos.ConversorDeEventos;
import ticketera.plataforma.eventos.EsquemasDeEventos;
import ticketera.plataforma.observabilidad.CorrelacionKafka;
import ticketera.plataforma.observabilidad.TrazasW3C;

/** ProductorKafkaAvroTest comprueba el mensaje que se envía y la configuración, sin un broker */
class ProductorKafkaAvroTest {

    /** EVENTO es la fila que se publica en las pruebas */
    private static final EventoPendiente EVENTO = new EventoPendiente(
            UUID.randomUUID(), "ReservaExpirada", "reserva-expirada", "reserva-7", """
            {"eventId": "x", "occurredAt": 1, "reservaId": "reserva-7", "eventoId": "e", "asientoId": "a",
             "compradorId": "c"}
            """, "corr-9");

    /** REGISTRO es el valor Avro de la fila */
    private static final GenericRecord REGISTRO = new ConversorDeEventos(new EsquemasDeEventos())
            .convertir(EVENTO.tipoEvento(), EVENTO.topico(), EVENTO.contenido());

    private final MockProducer<String, Object> simulado =
            new MockProducer<>(true, null, new StringSerializer(), (topico, valor) -> new byte[0]);
    private final AtomicInteger creados = new AtomicInteger();
    private final ProductorKafkaAvro productor = new ProductorKafkaAvro(() -> {
        creados.incrementAndGet();
        return simulado;
    }, Duration.ofSeconds(1));

    /** enviaClaveValorYCabeceras verifica el mensaje y que el productor se crea una sola vez y solo al usarlo */
    @Test
    void enviaClaveValorYCabeceras() {
        assertEquals(0, creados.get());

        ProductorDeEventos.Confirmacion primera = productor.enviar(EVENTO, REGISTRO, "corr-9");
        ProductorDeEventos.Confirmacion segunda = productor.enviar(EVENTO, REGISTRO, "corr-9");

        assertEquals(new ProductorDeEventos.Confirmacion(0, 0), primera);
        assertEquals(new ProductorDeEventos.Confirmacion(0, 1), segunda);
        assertEquals(1, creados.get());
        ProducerRecord<String, Object> mensaje = simulado.history().getFirst();
        assertEquals("reserva-expirada", mensaje.topic());
        assertEquals("reserva-7", mensaje.key());
        assertEquals(REGISTRO, mensaje.value());
        assertEquals("corr-9", CorrelacionKafka.leer(mensaje.headers()));
        assertEquals("corr-9", cabecera(mensaje, "x-correlation-id"));
        assertEquals(EVENTO.id().toString(), cabecera(mensaje, "eventId"));
        assertEquals(2, mensaje.headers().toArray().length);
    }

    /** conTrazaActivaViajaElTraceparent verifica que el envío lleva el contexto del span en curso junto a la correlación */
    @Test
    void conTrazaActivaViajaElTraceparent() {
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        try (Scope ambito = TrazasW3C.contextoDe(traceparent).makeCurrent()) {
            productor.enviar(EVENTO, REGISTRO, "corr-9");
        }

        ProducerRecord<String, Object> mensaje = simulado.history().getFirst();
        assertEquals(traceparent, cabecera(mensaje, "traceparent"));
        assertEquals("corr-9", cabecera(mensaje, "x-correlation-id"));
        assertEquals(3, mensaje.headers().toArray().length);
    }

    /** unaCorrelacionInaceptableNoViajaEnLaCabecera verifica que se reemplaza por un id nuevo */
    @Test
    void unaCorrelacionInaceptableNoViajaEnLaCabecera() {
        productor.enviar(EVENTO, REGISTRO, "no vale: tiene espacios");

        String enviada = cabecera(simulado.history().getFirst(), "x-correlation-id");
        assertNotEquals("no vale: tiene espacios", enviada);
        assertEquals(enviada, UUID.fromString(enviada).toString());
    }

    /** unaFallaDelClienteSeEntregaComoFalloDeEnvio verifica que la causa queda en el mensaje */
    @Test
    void unaFallaDelClienteSeEntregaComoFalloDeEnvio() {
        simulado.sendException = new KafkaException("sin conexión");

        FalloDeEnvio falla = assertThrows(FalloDeEnvio.class, () -> productor.enviar(EVENTO, REGISTRO, "corr-9"));

        assertTrue(falla.getMessage().contains("sin conexión"), falla.getMessage());
    }

    /** cerrarEntregaLoPendiente verifica el flush antes del cierre */
    @Test
    void cerrarEntregaLoPendiente() {
        productor.enviar(EVENTO, REGISTRO, "corr-9");

        productor.close();

        assertTrue(simulado.flushed());
        assertTrue(simulado.closed());
    }

    /** laConfiguracionPideEntregaIdempotenteYNoRegistraEsquemas verifica las propiedades que fijan la garantía */
    @Test
    void laConfiguracionPideEntregaIdempotenteYNoRegistraEsquemas() {
        Map<String, Object> valores = ProductorKafkaAvro.configuracion(PublicadorDeOutboxTest.propiedades(20));

        assertEquals("all", valores.get("acks"));
        assertEquals(true, valores.get("enable.idempotence"));
        assertEquals(false, valores.get("auto.register.schemas"));
        assertEquals(true, valores.get("use.latest.version"));
        assertEquals("TopicNameStrategy", ((Class<?>) valores.get("value.subject.name.strategy")).getSimpleName());
        assertEquals(1000, valores.get("max.block.ms"));
        assertEquals(1000, valores.get("delivery.timeout.ms"));
    }

    /** sinBrokerElEnvioFallaEnPocoTiempo verifica con el cliente real que una caída no deja el hilo esperando */
    @Test
    @Timeout(15)
    void sinBrokerElEnvioFallaEnPocoTiempo() {
        for (String servidores : new String[] {"127.0.0.1:1", "no-existe.invalid:9092"}) {
            try (ProductorKafkaAvro real = ProductorKafkaAvro.conectadoA(new PropiedadesDeEventos(servidores,
                    "http://127.0.0.1:1", Duration.ofSeconds(1), 50, 20, Duration.ofSeconds(30),
                    Duration.ofSeconds(1)))) {
                assertThrows(FalloDeEnvio.class, () -> real.enviar(EVENTO, REGISTRO, "corr-9"));
            }
        }
    }

    /** cabecera devuelve el texto de un header del mensaje */
    private static String cabecera(ProducerRecord<String, Object> mensaje, String nombre) {
        return new String(mensaje.headers().lastHeader(nombre).value(), StandardCharsets.UTF_8);
    }
}
