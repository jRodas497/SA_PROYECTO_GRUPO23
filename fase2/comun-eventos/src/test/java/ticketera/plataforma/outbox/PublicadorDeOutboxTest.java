package ticketera.plataforma.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ticketera.plataforma.eventos.ConversorDeEventos;
import ticketera.plataforma.eventos.EsquemasDeEventos;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.seguridad.RegistroCapturado;

/** PublicadorDeOutboxTest comprueba el orden, las fallas y los reintentos con tablas y productor en memoria */
class PublicadorDeOutboxTest {

    /** MAXIMO es el número de intentos de las pruebas */
    private static final int MAXIMO = 3;

    /** COMPRADOR es un valor del contenido que no debe aparecer en los registros */
    private static final String COMPRADOR = "comprador-que-no-se-escribe";

    private final TablasEnMemoria tablas = new TablasEnMemoria();
    private final ProductorFalso productor = new ProductorFalso();
    private final PublicadorDeOutbox publicador = new PublicadorDeOutbox(tablas,
            new ConversorDeEventos(new EsquemasDeEventos()), productor, propiedades(MAXIMO));
    private final RegistroCapturado registro = new RegistroCapturado("ticketera.plataforma");

    /** TRACE_ID es el trace_id de la operación que dejó la fila en la Outbox */
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    /** SPAN_ORIGEN es el span que escribió la fila */
    private static final String SPAN_ORIGEN = "00f067aa0ba902b7";

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            .build();
    private final PublicadorDeOutbox conTrazas = new PublicadorDeOutbox(tablas,
            new ConversorDeEventos(new EsquemasDeEventos()), productor, propiedades(MAXIMO), sdk);

    /** soltar deja de capturar y cierra el SDK de trazas */
    @AfterEach
    void soltar() {
        registro.close();
        sdk.close();
    }

    /** elEnvioQuedaEnLaTrazaDeLaFila verifica el span de envío hijo del guardado y el traceparent que viaja a Kafka */
    @Test
    void elEnvioQuedaEnLaTrazaDeLaFila() {
        EventoPendiente base = boleto("corr-1");
        tablas.agregar("notificaciones", new EventoPendiente(base.id(), base.tipoEvento(), base.topico(),
                base.clave(), base.contenido(), base.correlacion(), "00-" + TRACE_ID + "-" + SPAN_ORIGEN + "-01"));

        conTrazas.publicarPendientes();

        assertEquals(1, spans.getFinishedSpanItems().size());
        SpanData envio = spans.getFinishedSpanItems().getFirst();
        assertEquals("send boleto-emitido", envio.getName());
        assertEquals(SpanKind.PRODUCER, envio.getKind());
        assertEquals(TRACE_ID, envio.getTraceId());
        assertEquals(SPAN_ORIGEN, envio.getParentSpanId());
        assertEquals("boleto-emitido", envio.getAttributes().get(AttributeKey.stringKey("messaging.destination.name")));
        assertEquals("00-" + TRACE_ID + "-" + envio.getSpanId() + "-01", productor.trazas.getFirst());
        assertEquals("corr-1", productor.envios.getFirst().correlacion());
    }

    /** sinTrazaGuardadaElEnvioEmpiezaUnaTraza verifica que una fila vieja o de una tarea programada se publica igual */
    @Test
    void sinTrazaGuardadaElEnvioEmpiezaUnaTraza() {
        UUID fila = tablas.agregar("notificaciones", boleto("corr-1"));

        conTrazas.publicarPendientes();

        assertEquals(List.of(fila), productor.publicados());
        SpanData envio = spans.getFinishedSpanItems().getFirst();
        assertFalse(envio.getParentSpanContext().isValid());
        assertTrue(productor.trazas.getFirst().contains(envio.getTraceId()));
    }

    /** unaFallaDeEnvioQuedaEnElSpan verifica que el span de envío fallido se marca con error */
    @Test
    void unaFallaDeEnvioQuedaEnElSpan() {
        UUID fila = tablas.agregar("notificaciones", boleto("corr-1"));
        productor.queFallan.add(fila);

        conTrazas.publicarPendientes();

        SpanData envio = spans.getFinishedSpanItems().getFirst();
        assertEquals(StatusCode.ERROR, envio.getStatus().getStatusCode());
    }

    /** sinSdkNoHayTraceparent verifica que el constructor sin trazas no escribe el header ni falla */
    @Test
    void sinSdkNoHayTraceparent() {
        tablas.agregar("notificaciones", boleto("corr-1"));

        publicador.publicarPendientes();

        assertNull(productor.trazas.getFirst());
        assertTrue(spans.getFinishedSpanItems().isEmpty());
    }

    /** publicaEnOrdenYMarcaCadaFila verifica el orden de envío, la correlación de la fila y las marcas */
    @Test
    void publicaEnOrdenYMarcaCadaFila() {
        UUID primera = tablas.agregar("notificaciones", boleto("corr-1"));
        UUID segunda = tablas.agregar("notificaciones", boleto("corr-2"));
        UUID tercera = tablas.agregar("notificaciones", boleto(null));

        publicador.publicarPendientes();

        assertEquals(List.of(primera, segunda, tercera), productor.publicados());
        assertEquals(List.of(primera, segunda, tercera), tablas.publicadas);
        assertEquals("corr-1", productor.envios.get(0).correlacion());
        assertEquals("corr-2", productor.envios.get(1).correlacion());
        assertEquals(36, productor.envios.get(2).correlacion().length());
        assertNull(Correlacion.actual());
    }

    /** unaFallaDeKafkaCortaElLoteDeEsaTabla verifica que la fila queda pendiente y no se adelantan las siguientes */
    @Test
    void unaFallaDeKafkaCortaElLoteDeEsaTabla() {
        UUID primera = tablas.agregar("notificaciones", boleto("corr-1"));
        UUID segunda = tablas.agregar("notificaciones", boleto("corr-2"));
        UUID deOtraTabla = tablas.agregar("inventario", boleto("corr-3"));
        productor.queFallan.add(primera);

        publicador.publicarPendientes();

        assertEquals(List.of(primera, deOtraTabla), productor.intentados);
        assertEquals(List.of(deOtraTabla), tablas.publicadas);
        assertEquals(1, tablas.intentos(primera));
        assertTrue(tablas.error(primera).contains("broker caído"), tablas.error(primera));
        assertEquals(0, tablas.intentos(segunda));

        productor.queFallan.clear();
        publicador.publicarPendientes();

        assertEquals(List.of(deOtraTabla, primera, segunda), productor.publicados());
    }

    /** unErrorPermanenteSeMarcaYSeSigueConLasDemas verifica que un contenido inválido no bloquea la tabla */
    @Test
    void unErrorPermanenteSeMarcaYSeSigueConLasDemas() {
        UUID invalida = tablas.agregar("notificaciones",
                new EventoPendiente(UUID.randomUUID(), "BoletoEmitido", "boleto-emitido", "r", "{}", "corr-1"));
        UUID valida = tablas.agregar("notificaciones", boleto("corr-2"));

        publicador.publicarPendientes();

        assertEquals(List.of(valida), productor.publicados());
        assertEquals(1, tablas.intentos(invalida));
        assertEquals("permanente: Falta el campo eventId", tablas.error(invalida));
    }

    /** unaFallaDeEnvioSeReintentaSinLimite verifica que pasar del máximo no abandona la fila ni adelanta la siguiente */
    @Test
    void unaFallaDeEnvioSeReintentaSinLimite() {
        UUID primera = tablas.agregar("notificaciones", boleto("corr-1"));
        UUID segunda = tablas.agregar("notificaciones", boleto("corr-2"));
        productor.queFallan.add(primera);

        for (int ciclo = 0; ciclo < MAXIMO * 4; ciclo++) {
            publicador.publicarPendientes();
        }

        assertEquals(MAXIMO * 4, productor.intentados.size());
        assertEquals(MAXIMO * 4, tablas.intentos(primera));
        assertEquals(0, tablas.intentos(segunda));
        assertTrue(productor.publicados().isEmpty());
        assertTrue(mensajes(Level.ERROR).stream().noneMatch(mensaje -> mensaje.contains("deja de reintentarse")));

        productor.queFallan.clear();
        publicador.publicarPendientes();

        assertEquals(List.of(primera, segunda), productor.publicados());
    }

    /** hayUnSoloAvisoPorCicloMientrasDureLaFalla verifica que dos tablas caídas no duplican el error */
    @Test
    void hayUnSoloAvisoPorCicloMientrasDureLaFalla() {
        productor.queFallan.add(tablas.agregar("notificaciones", boleto("corr-1")));
        productor.queFallan.add(tablas.agregar("inventario", boleto("corr-2")));

        publicador.publicarPendientes();
        assertEquals(1, mensajes(Level.ERROR).size());

        publicador.publicarPendientes();
        publicador.publicarPendientes();
        assertEquals(3, mensajes(Level.ERROR).size());
        assertEquals(6, productor.intentados.size());
    }

    /** unErrorPermanenteSeAbandonaAlLlegarAlMaximo verifica que no se vuelve a intentar y que el registro la nombra */
    @Test
    void unErrorPermanenteSeAbandonaAlLlegarAlMaximo() {
        UUID invalida = tablas.agregar("notificaciones",
                new EventoPendiente(UUID.randomUUID(), "BoletoEmitido", "boleto-emitido", "r", "{}", "corr-1"));

        for (int ciclo = 0; ciclo < MAXIMO + 2; ciclo++) {
            publicador.publicarPendientes();
        }

        assertEquals(MAXIMO, tablas.intentos(invalida));
        assertTrue(productor.intentados.isEmpty());
        assertEquals(1, mensajes(Level.ERROR).stream()
                .filter(mensaje -> mensaje.contains("deja de reintentarse") && mensaje.contains(invalida.toString())
                        && mensaje.contains("notificaciones.outbox"))
                .count());
    }

    /** soloRegistraLineasCuandoHayPendientesOCambiaElEstado verifica que los ciclos vacíos no escriben nada */
    @Test
    void soloRegistraLineasCuandoHayPendientesOCambiaElEstado() {
        publicador.publicarPendientes();
        assertTrue(registro.todos().isEmpty());

        tablas.agregar("notificaciones", boleto("corr-1"));
        publicador.publicarPendientes();
        publicador.publicarPendientes();
        publicador.publicarPendientes();

        assertEquals(List.of("Outbox de notificaciones: 1 pendientes, el más antiguo de hace 7 s",
                "Evento publicado desde notificaciones.outbox en boleto-emitido",
                "Outbox de notificaciones: sin pendientes"), mensajes(Level.INFO));
    }

    /** cadaPublicacionDejaUnaLineaConSusDatosYSuCorrelacion verifica los campos de la línea de cada evento */
    @Test
    void cadaPublicacionDejaUnaLineaConSusDatosYSuCorrelacion() {
        UUID primera = tablas.agregar("notificaciones", boleto("corr-1"));
        UUID segunda = tablas.agregar("notificaciones", boleto("corr-2"));

        publicador.publicarPendientes();

        List<ILoggingEvent> lineas = publicados();
        assertEquals(2, lineas.size());
        Map<String, String> campos = new HashMap<>(campos(lineas.get(0)));
        assertTrue(Long.parseLong(campos.remove("duracionMs")) >= 0);
        assertEquals(Map.of("modulo", "notificaciones", "operacion", "publicarEvento", "resultado", "OK",
                "tabla", "notificaciones.outbox", "topico", "boleto-emitido", "clave", "r-1",
                "eventId", primera.toString(), "particion", "0", "offset", "0"), campos);
        assertEquals(segunda.toString(), campos(lineas.get(1)).get("eventId"));
        assertEquals("1", campos(lineas.get(1)).get("offset"));
        assertEquals("corr-1", lineas.get(0).getMDCPropertyMap().get(Correlacion.CLAVE));
        assertEquals("corr-2", lineas.get(1).getMDCPropertyMap().get(Correlacion.CLAVE));
    }

    /** lasFallasLlevanModuloOperacionYResultado verifica el nivel y los campos de cada clase de problema */
    @Test
    void lasFallasLlevanModuloOperacionYResultado() {
        productor.queFallan.add(tablas.agregar("inventario", boleto("corr-1")));
        UUID invalida = tablas.agregar("notificaciones",
                new EventoPendiente(UUID.randomUUID(), "BoletoEmitido", "boleto-emitido", "r-1", "{}", "corr-2"));

        for (int ciclo = 0; ciclo < MAXIMO; ciclo++) {
            publicador.publicarPendientes();
        }

        ILoggingEvent envio = primera(Level.ERROR, "ENVIO_FALLIDO");
        assertEquals("inventario", campos(envio).get("modulo"));
        assertEquals("publicarEvento", campos(envio).get("operacion"));
        assertEquals("inventario.outbox", campos(envio).get("tabla"));
        assertTrue(campos(envio).containsKey("duracionMs"));
        assertEquals("corr-1", envio.getMDCPropertyMap().get(Correlacion.CLAVE));

        ILoggingEvent aviso = primera(Level.WARN, "CONTENIDO_INVALIDO");
        assertEquals("notificaciones", campos(aviso).get("modulo"));
        assertEquals(invalida.toString(), campos(aviso).get("eventId"));
        assertEquals(invalida.toString(), campos(primera(Level.ERROR, "ABANDONADO")).get("eventId"));
        assertEquals("PENDIENTES", campos(registro.eventos(Level.INFO).getFirst()).get("resultado"));
    }

    /** elContenidoDeLasFilasNoSeEscribe verifica que ni al publicar, fallar o rechazar aparece el contenido */
    @Test
    void elContenidoDeLasFilasNoSeEscribe() {
        tablas.agregar("notificaciones", boleto("corr-1"));
        productor.queFallan.add(tablas.agregar("inventario", boleto("corr-2")));
        tablas.agregar("pagos", new EventoPendiente(UUID.randomUUID(), "BoletoEmitido", "boleto-emitido", "r-1",
                "{\"eventId\": \"%s\", \"occurredAt\": \"%s\"}".formatted(COMPRADOR, COMPRADOR), "corr-3"));

        publicador.publicarPendientes();

        assertEquals(1, publicados().size());
        assertFalse(registro.contiene(COMPRADOR));
        assertFalse(registro.contiene("compradorId"));
    }

    /** detenerCierraElProductor verifica la parada del programador y el cierre */
    @Test
    void detenerCierraElProductor() {
        publicador.iniciar();
        publicador.detener();

        assertTrue(productor.cerrado);
    }

    /** mensajes devuelve el texto de los registros de un nivel */
    private List<String> mensajes(Level nivel) {
        return registro.eventos(nivel).stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** primera devuelve la primera línea de un nivel con el resultado indicado */
    private ILoggingEvent primera(Level nivel, String resultado) {
        return registro.eventos(nivel).stream()
                .filter(evento -> resultado.equals(campos(evento).get("resultado")))
                .findFirst()
                .orElseThrow();
    }

    /** publicados devuelve las líneas que informan un evento publicado */
    private List<ILoggingEvent> publicados() {
        return registro.eventos(Level.INFO).stream()
                .filter(evento -> evento.getFormattedMessage().startsWith("Evento publicado"))
                .toList();
    }

    /** campos devuelve los pares clave-valor de un registro como texto */
    private static Map<String, String> campos(ILoggingEvent evento) {
        return evento.getKeyValuePairs().stream()
                .collect(Collectors.toMap(par -> par.key, par -> String.valueOf(par.value)));
    }

    /** propiedades arma una configuración con el máximo de intentos indicado */
    static PropiedadesDeEventos propiedades(int maximoIntentos) {
        return new PropiedadesDeEventos("127.0.0.1:1", "http://127.0.0.1:1", Duration.ofSeconds(60), 50,
                maximoIntentos, Duration.ofSeconds(30), Duration.ofSeconds(1));
    }

    /** boleto crea una fila válida de BoletoEmitido con la correlación indicada */
    private static EventoPendiente boleto(String correlacion) {
        UUID id = UUID.randomUUID();
        String contenido = """
                {"eventId": "%s", "occurredAt": 1800000000000, "reservaId": "r-1", "ordenId": "o-1",
                 "boletoId": "b-1", "eventoId": "e-1", "asientoId": "a-1", "compradorId": "%s"}
                """.formatted(id, COMPRADOR);
        return new EventoPendiente(id, "BoletoEmitido", "boleto-emitido", "r-1", contenido, correlacion);
    }

    /** TablasEnMemoria imita las tablas outbox sin base de datos */
    private static final class TablasEnMemoria implements RepositorioDePendientes {

        private final Map<String, List<EventoPendiente>> filas = new LinkedHashMap<>();
        private final Map<UUID, Integer> intentos = new LinkedHashMap<>();
        private final Map<UUID, String> errores = new LinkedHashMap<>();
        private final Set<UUID> permanentes = new HashSet<>();
        private final List<UUID> publicadas = new ArrayList<>();

        /** agregar pone una fila al final de la tabla del esquema y devuelve su id */
        UUID agregar(String esquema, EventoPendiente evento) {
            filas.computeIfAbsent(esquema, nombre -> new ArrayList<>()).add(evento);
            return evento.id();
        }

        /** intentos devuelve los intentos fallidos de una fila */
        int intentos(UUID id) {
            return intentos.getOrDefault(id, 0);
        }

        /** error devuelve el último error guardado de una fila */
        String error(UUID id) {
            return errores.get(id);
        }

        /** esquemasConOutbox devuelve los esquemas que tienen filas */
        @Override
        public List<String> esquemasConOutbox() {
            return List.copyOf(filas.keySet());
        }

        /** resumir cuenta las filas pendientes con una antigüedad fija */
        @Override
        public ResumenDePendientes resumir(String esquema, int maximoIntentos) {
            return new ResumenDePendientes(
                    bloquearPendientes(esquema, Integer.MAX_VALUE, maximoIntentos).size(), Duration.ofSeconds(7));
        }

        /** enTransaccion ejecuta el trabajo sin más */
        @Override
        public void enTransaccion(Runnable trabajo) {
            trabajo.run();
        }

        /** bloquearPendientes devuelve las filas sin publicar que admiten reintentos */
        @Override
        public List<EventoPendiente> bloquearPendientes(String esquema, int lote, int maximoIntentos) {
            return filas.get(esquema).stream()
                    .filter(evento -> !publicadas.contains(evento.id())
                            && (intentos(evento.id()) < maximoIntentos || !permanentes.contains(evento.id())))
                    .limit(lote)
                    .toList();
        }

        /** marcarPublicado anota la fila como publicada */
        @Override
        public void marcarPublicado(String esquema, UUID id) {
            publicadas.add(id);
        }

        /** marcarErrorTransitorio suma un intento y guarda el error */
        @Override
        public void marcarErrorTransitorio(String esquema, UUID id, String error) {
            errores.put(id, error);
            intentos.merge(id, 1, Integer::sum);
        }

        /** marcarErrorPermanente recuerda que la fila tiene máximo de intentos */
        @Override
        public int marcarErrorPermanente(String esquema, UUID id, String error) {
            permanentes.add(id);
            errores.put(id, "permanente: " + error);
            return intentos.merge(id, 1, Integer::sum);
        }
    }
}
