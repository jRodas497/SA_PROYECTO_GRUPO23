package ticketera.plataforma.outbox;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.avro.generic.GenericRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;
import ticketera.plataforma.eventos.ConversorDeEventos;
import ticketera.plataforma.eventos.ErrorDeConversion;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasW3C;

/** PublicadorDeOutbox lleva a Kafka, cada cierto intervalo, las filas pendientes de todas las tablas outbox */
public final class PublicadorDeOutbox {

    /** LOG registra lo publicado, el atraso, las fallas de envío y las filas abandonadas */
    private static final Logger LOG = LoggerFactory.getLogger(PublicadorDeOutbox.class);

    /** PUBLICAR es la operación de las líneas que tratan de una fila */
    private static final String PUBLICAR = "publicarEvento";

    /** REVISAR es la operación de las líneas que tratan del atraso de una tabla */
    private static final String REVISAR = "revisarOutbox";

    /** INSTRUMENTACION es el nombre con el que se registran los spans de envío del publicador */
    public static final String INSTRUMENTACION = "ticketera.outbox";

    private final RepositorioDePendientes pendientes;
    private final ConversorDeEventos conversor;
    private final ProductorDeEventos productor;
    private final PropiedadesDeEventos propiedades;
    private final Tracer tracer;
    private final Set<String> conAtraso = new HashSet<>();
    private ScheduledExecutorService programador;
    private boolean fallaDeEnvioAvisada;
    private volatile boolean deteniendo;

    /** PublicadorDeOutbox recibe las tablas, el conversor, el productor y la configuración, sin exportar trazas */
    public PublicadorDeOutbox(RepositorioDePendientes pendientes, ConversorDeEventos conversor,
            ProductorDeEventos productor, PropiedadesDeEventos propiedades) {
        this(pendientes, conversor, productor, propiedades, OpenTelemetry.noop());
    }

    /** PublicadorDeOutbox recibe además el SDK con el que abre un span de envío por cada fila */
    public PublicadorDeOutbox(RepositorioDePendientes pendientes, ConversorDeEventos conversor,
            ProductorDeEventos productor, PropiedadesDeEventos propiedades, OpenTelemetry openTelemetry) {
        this.pendientes = pendientes;
        this.conversor = conversor;
        this.productor = productor;
        this.propiedades = propiedades;
        this.tracer = openTelemetry.getTracer(INSTRUMENTACION);
    }

    /** iniciar programa los ciclos en un hilo propio, dejando el intervalo entre el fin de uno y el siguiente */
    public void iniciar() {
        programador = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("publicador-outbox").factory());
        long pausa = propiedades.intervalo().toMillis();
        programador.scheduleWithFixedDelay(this::publicarPendientes, pausa, pausa, TimeUnit.MILLISECONDS);
    }

    /** detener deja terminar la fila en curso y cierra el productor */
    public void detener() {
        deteniendo = true;
        if (programador != null) {
            programador.shutdown();
            try {
                if (!programador.awaitTermination(propiedades.tiempoEnvio().toMillis() * 3, TimeUnit.MILLISECONDS)) {
                    programador.shutdownNow();
                }
            } catch (InterruptedException falla) {
                programador.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        productor.close();
    }

    /** publicarPendientes hace un ciclo por todas las tablas sin dejar que una falla detenga los siguientes */
    void publicarPendientes() {
        try {
            fallaDeEnvioAvisada = false;
            for (String esquema : pendientes.esquemasConOutbox()) {
                publicarTabla(esquema);
            }
        } catch (RuntimeException | LinkageError falla) {
            registro(Level.ERROR, "plataforma", "cicloDePublicacion", "EXCEPCION")
                    .log("Falló el ciclo del publicador de la Outbox: {}", falla.toString());
        }
    }

    /** publicarTabla informa el atraso de una tabla y publica su siguiente lote */
    private void publicarTabla(String esquema) {
        ResumenDePendientes resumen = pendientes.resumir(esquema, propiedades.maximoIntentos());
        if (resumen.cantidad() == 0) {
            if (conAtraso.remove(esquema)) {
                registro(Level.INFO, esquema, REVISAR, "SIN_PENDIENTES").log("Outbox de {}: sin pendientes", esquema);
            }
            return;
        }
        conAtraso.add(esquema);
        registro(Level.INFO, esquema, REVISAR, "PENDIENTES").log("Outbox de {}: {} pendientes, el más antiguo de hace {} s",
                esquema, resumen.cantidad(), resumen.antiguedad().toSeconds());
        pendientes.enTransaccion(() -> publicarLote(esquema));
    }

    /** publicarLote publica en orden y corta en la primera falla de envío para no adelantar filas posteriores */
    private void publicarLote(String esquema) {
        for (EventoPendiente evento : pendientes.bloquearPendientes(
                esquema, propiedades.lote(), propiedades.maximoIntentos())) {
            if (deteniendo || !publicar(esquema, evento)) {
                return;
            }
        }
    }

    /**
     * publicar abre el span de envío como hijo del traceparent guardado con la fila, así el envío queda en la misma
     * traza que la operación que escribió el evento, y procesa la fila dentro de él
     */
    private boolean publicar(String esquema, EventoPendiente evento) {
        Span span = tracer.spanBuilder("send " + evento.topico())
                .setParent(TrazasW3C.contextoDe(evento.traza()))
                .setSpanKind(SpanKind.PRODUCER)
                .setAttribute("messaging.system", "kafka")
                .setAttribute("messaging.operation.type", "send")
                .setAttribute("messaging.destination.name", evento.topico())
                .setAttribute("messaging.message.id", evento.id().toString())
                .setAttribute("messaging.kafka.message.key", evento.clave())
                .setAttribute("ticketera.outbox.tabla", esquema + ".outbox")
                .startSpan();
        try (Scope activo = span.makeCurrent()) {
            return publicarFila(esquema, evento, span);
        } finally {
            span.end();
        }
    }

    /** publicarFila procesa una fila con su correlación abierta e indica si se puede seguir con el lote */
    private boolean publicarFila(String esquema, EventoPendiente evento, Span span) {
        String correlacion = Correlacion.normalizar(evento.correlacion());
        try (Correlacion.Ambito ambito = Correlacion.abrir(correlacion)) {
            GenericRecord registro;
            try {
                registro = conversor.convertir(evento.tipoEvento(), evento.topico(), evento.contenido());
            } catch (ErrorDeConversion falla) {
                span.setStatus(StatusCode.ERROR, "contenido inválido");
                abandonarSiSeAgota(esquema, evento, falla.getMessage());
                return true;
            }
            long inicio = System.nanoTime();
            ProductorDeEventos.Confirmacion confirmacion;
            try {
                confirmacion = productor.enviar(evento, registro, correlacion);
            } catch (FalloDeEnvio falla) {
                span.setStatus(StatusCode.ERROR, "envío fallido");
                span.recordException(falla);
                long duracion = (System.nanoTime() - inicio) / 1_000_000;
                pendientes.marcarErrorTransitorio(esquema, evento.id(), falla.getMessage());
                avisarFallaDeEnvio(esquema, evento, falla.getMessage(), duracion);
                return false;
            }
            long duracion = (System.nanoTime() - inicio) / 1_000_000;
            span.setAttribute("messaging.destination.partition.id", String.valueOf(confirmacion.particion()));
            span.setAttribute("messaging.kafka.offset", confirmacion.offset());
            pendientes.marcarPublicado(esquema, evento.id());
            registrarPublicado(esquema, evento, confirmacion, duracion);
            return true;
        }
    }

    /** registrarPublicado escribe de dónde salió el evento y dónde quedó, sin su contenido */
    private void registrarPublicado(String esquema, EventoPendiente evento,
            ProductorDeEventos.Confirmacion confirmacion, long duracion) {
        registroDeFila(Level.INFO, esquema, evento, "OK")
                .addKeyValue("particion", confirmacion.particion())
                .addKeyValue("offset", confirmacion.offset())
                .addKeyValue("duracionMs", duracion)
                .log("Evento publicado desde {}.outbox en {}", esquema, evento.topico());
    }

    /** avisarFallaDeEnvio escribe un solo error por ciclo aunque fallen varias tablas */
    private void avisarFallaDeEnvio(String esquema, EventoPendiente evento, String error, long duracion) {
        if (!fallaDeEnvioAvisada) {
            fallaDeEnvioAvisada = true;
            registroDeFila(Level.ERROR, esquema, evento, "ENVIO_FALLIDO")
                    .addKeyValue("duracionMs", duracion)
                    .log("No se pudo publicar la fila {} de {}.outbox, queda pendiente y se reintenta: {}",
                            evento.id(), esquema, error);
        }
    }

    /** abandonarSiSeAgota cuenta el error permanente y avisa si la fila ya no se va a reintentar */
    private void abandonarSiSeAgota(String esquema, EventoPendiente evento, String error) {
        int intentos = pendientes.marcarErrorPermanente(esquema, evento.id(), error);
        if (intentos >= propiedades.maximoIntentos()) {
            registroDeFila(Level.ERROR, esquema, evento, "ABANDONADO")
                    .log("La fila {} de {}.outbox deja de reintentarse tras {} intentos: {}",
                            evento.id(), esquema, intentos, error);
        } else {
            registroDeFila(Level.WARN, esquema, evento, "CONTENIDO_INVALIDO")
                    .log("La fila {} de {}.outbox no se puede convertir: {}", evento.id(), esquema, error);
        }
    }

    /** registroDeFila empieza una línea con la tabla y la identidad de una fila, sin su contenido */
    private static LoggingEventBuilder registroDeFila(
            Level nivel, String esquema, EventoPendiente evento, String resultado) {
        return registro(nivel, esquema, PUBLICAR, resultado)
                .addKeyValue("tabla", esquema + ".outbox")
                .addKeyValue("topico", evento.topico())
                .addKeyValue("clave", evento.clave())
                .addKeyValue("eventId", evento.id().toString());
    }

    /** registro empieza una línea con los campos comunes a todos los módulos */
    private static LoggingEventBuilder registro(Level nivel, String modulo, String operacion, String resultado) {
        return LOG.atLevel(nivel)
                .addKeyValue("modulo", modulo)
                .addKeyValue("operacion", operacion)
                .addKeyValue("resultado", resultado);
    }
}
