package ticketera.ordenes.adaptador.programacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.grpc.Status;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ticketera.ordenes.adaptador.inventario.InventarioSinRespuesta;
import ticketera.ordenes.adaptador.pagos.PagosSinRespuesta;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.observabilidad.TrazasDePrueba;
import ticketera.plataforma.seguridad.RegistroCapturado;

/**
 * TareasDeLaSagaTest comprueba qué piden y qué registran las tareas de la Saga según los módulos que estén
 * disponibles, con puertos falsos cuya disponibilidad controla la prueba
 */
class TareasDeLaSagaTest {

    private static final Instant AHORA = Instant.parse("2026-12-16T20:00:00Z");

    private final PagosFalso pagos = new PagosFalso();
    private final InventarioFalso inventario = new InventarioFalso();
    private final RepositorioFalso repositorio = new RepositorioFalso();
    private final OrquestadorDeCompra saga = new OrquestadorDeCompra(repositorio, inventario, pagos, null,
            Clock.fixed(AHORA, ZoneOffset.UTC));
    private final TareasDeLaSaga tareas = new TareasDeLaSaga(saga, Duration.ofSeconds(30));

    /** unaLiberacionAbandonadaSeRegistraComoErrorUnaSolaVez verifica el único registro de una orden sin arreglo */
    @Test
    void unaLiberacionAbandonadaSeRegistraComoErrorUnaSolaVez() {
        Orden orden = rechazada();
        repositorio.conLiberacion.add(orden);
        inventario.respuestas.add(new ErrorOrdenes(Motivo.NO_ENCONTRADO, "la reserva no existe"));

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();
            tareas.retomarDetenidas();

            List<ILoggingEvent> errores = registro.eventos(Level.ERROR);
            assertEquals(1, errores.size());
            assertEquals("LIBERACION_ABANDONADA", valor(errores.getFirst(), "resultado"));
            assertEquals(orden.ordenId(), valor(errores.getFirst(), "ordenId"));
        }
        assertEquals(1, inventario.liberadas.size(), "la bandera se apagó, la pasada siguiente no la ve");
    }

    /** unaLiberacionHechaNoRegistraErrores verifica que liberar es una operación normal */
    @Test
    void unaLiberacionHechaNoRegistraErrores() {
        Orden orden = rechazada();
        repositorio.conLiberacion.add(orden);
        inventario.respuestas.add(null);

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();

            assertEquals(List.of(), registro.eventos(Level.ERROR));
            assertEquals("LIBERADA", valor(registro.eventos(Level.INFO).getFirst(), "resultado"));
            assertEquals(List.of(), registro.eventos(Level.DEBUG),
                    "con los módulos disponibles no hay nada que anotar");
        }
        assertEquals(List.of(orden.reservaId()), inventario.liberadas);
    }

    /** siInventarioNoRespondeLaLiberacionNoRegistraErroresYLaSiguienteSigue verifica que no responder no es un ERROR */
    @Test
    void siInventarioNoRespondeLaLiberacionNoRegistraErroresYLaSiguienteSigue() {
        Orden sinRespuesta = rechazada();
        Orden otra = rechazada();
        repositorio.conLiberacion.add(sinRespuesta);
        repositorio.conLiberacion.add(otra);
        inventario.respuestas.add(new InventarioSinRespuesta("LiberarReserva", Status.Code.UNAVAILABLE,
                new IllegalStateException("sin conexión")));
        inventario.respuestas.add(null);

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();

            assertEquals(List.of(), registro.eventos(Level.ERROR));
            assertEquals(List.of(), registro.eventos(Level.WARN));
            assertEquals(1, registro.eventos(Level.INFO).size(), "solo la liberación que sí se hizo");
        }
        assertEquals(List.of(sinRespuesta.reservaId(), otra.reservaId()), inventario.liberadas);
        assertTrue(repositorio.conLiberacion.contains(sinRespuesta), "sigue pendiente para la pasada siguiente");
        assertFalse(repositorio.conLiberacion.contains(otra));
    }

    /** unaFallaInesperadaDeLaLiberacionSigueRegistrandoElErrorConSuTraza verifica que solo lo esperado se silencia */
    @Test
    void unaFallaInesperadaDeLaLiberacionSigueRegistrandoElErrorConSuTraza() {
        Orden fallada = rechazada();
        Orden otra = rechazada();
        repositorio.conLiberacion.add(fallada);
        repositorio.conLiberacion.add(otra);
        inventario.respuestas.add(new IllegalStateException("Inventario no responde"));
        inventario.respuestas.add(null);

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();

            List<ILoggingEvent> errores = registro.eventos(Level.ERROR);
            assertEquals(1, errores.size());
            assertEquals("REINTENTO", valor(errores.getFirst(), "resultado"));
            assertEquals(fallada.ordenId(), valor(errores.getFirst(), "ordenId"));
            assertTrue(errores.getFirst().getThrowableProxy() != null, "la falla inesperada lleva su traza");
        }
        assertEquals(List.of(fallada.reservaId(), otra.reservaId()), inventario.liberadas);
    }

    /** conPagosNoDisponibleDesdeElPrincipioNoSeConsultaNiSeCobra verifica que la pasada se omite entera */
    @Test
    void conPagosNoDisponibleDesdeElPrincipioNoSeConsultaNiSeCobra() {
        repositorio.pendientesDeCobro.addAll(List.of(nueva(), nueva(), nueva()));
        pagos.disponible = false;

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.pedirCobros();

            assertEquals(List.of(), registro.eventos(Level.ERROR));
            assertEquals(List.of(), registro.eventos(Level.INFO));
            assertEquals(1, registro.eventos(Level.DEBUG).size(), "una sola anotación por pasada");
        }
        assertEquals(0, repositorio.consultasDeCobro, "ni siquiera se consultan las órdenes");
        assertEquals(List.of(), pagos.llamadas);
        assertEquals(3, repositorio.pendientesDeCobro.size());
    }

    /** siElCircuitoSeAbreAMitadDeLaPasadaSeCortaAhi verifica que se corta cuando Pagos deja de estar disponible */
    @Test
    void siElCircuitoSeAbreAMitadDeLaPasadaSeCortaAhi() {
        List<Orden> lote = List.of(nueva(), nueva(), nueva(), nueva(), nueva());
        repositorio.pendientesDeCobro.addAll(lote);
        pagos.abrirTrasLaLlamada = 2;

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.pedirCobros();

            assertEquals(List.of(), registro.eventos(Level.ERROR));
            assertEquals(2, registro.eventos(Level.INFO).size());
            List<ILoggingEvent> anotaciones = registro.eventos(Level.DEBUG);
            assertEquals(1, anotaciones.size(), "una sola anotación por pasada");
            assertEquals(3, valor(anotaciones.getFirst(), "omitidas"));
        }
        assertEquals(List.of(lote.get(0).ordenId(), lote.get(1).ordenId()), pagos.llamadas);
        assertEquals(lote.subList(2, 5), repositorio.pendientesDeCobro, "las demás esperan la pasada siguiente");
    }

    /** unaFallaAisladaConElCircuitoCerradoNoDetieneElResto verifica que no responder una orden no corta la pasada */
    @Test
    void unaFallaAisladaConElCircuitoCerradoNoDetieneElResto() {
        List<Orden> lote = List.of(nueva(), nueva(), nueva());
        repositorio.pendientesDeCobro.addAll(lote);
        pagos.fallas.put(lote.get(1).ordenId(),
                new PagosSinRespuesta("CobrarOrden", Status.Code.DEADLINE_EXCEEDED,
                        new IllegalStateException("lento")));

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.pedirCobros();

            assertEquals(List.of(), registro.eventos(Level.ERROR));
            assertEquals(List.of(), registro.eventos(Level.WARN));
            assertEquals(List.of(), registro.eventos(Level.DEBUG), "el circuito no se abrió, no se recortó nada");
            assertEquals(2, registro.eventos(Level.INFO).size());
        }
        assertEquals(List.of(lote.get(0).ordenId(), lote.get(1).ordenId(), lote.get(2).ordenId()), pagos.llamadas);
        assertEquals(List.of(lote.get(1)), repositorio.pendientesDeCobro, "la que falló se reintenta en otra pasada");
    }

    /** unaFallaInesperadaDelCobroSigueRegistrandoElError verifica que solo no responder se silencia */
    @Test
    void unaFallaInesperadaDelCobroSigueRegistrandoElError() {
        List<Orden> lote = List.of(nueva(), nueva());
        repositorio.pendientesDeCobro.addAll(lote);
        pagos.fallas.put(lote.get(0).ordenId(), new IllegalStateException("fallo inesperado"));

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.pedirCobros();

            List<ILoggingEvent> errores = registro.eventos(Level.ERROR);
            assertEquals(1, errores.size());
            assertEquals("REINTENTO", valor(errores.getFirst(), "resultado"));
        }
        assertEquals(2, pagos.llamadas.size());
    }

    /** cadaCombinacionDeDisponibilidadPideLosEstadosQuePuedeAtender verifica los estados que se piden al repositorio */
    @ParameterizedTest
    @CsvSource({
            "true,  true,  PAGO_APROBADO|CONFIRMANDO_ASIENTO|PENDIENTE_BOLETO|COMPENSANDO",
            "false, true,  PAGO_APROBADO|CONFIRMANDO_ASIENTO|PENDIENTE_BOLETO",
            "true,  false, PENDIENTE_BOLETO",
            "false, false, PENDIENTE_BOLETO"})
    void cadaCombinacionDeDisponibilidadPideLosEstadosQuePuedeAtender(boolean conPagos, boolean conInventario,
            String esperados) {
        pagos.disponible = conPagos;
        inventario.disponible = conInventario;
        Set<EstadoOrden> estados = EnumSet.noneOf(EstadoOrden.class);
        for (String nombre : esperados.split("\\|")) {
            estados.add(EstadoOrden.valueOf(nombre));
        }

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();

            assertEquals(conPagos && conInventario ? 0 : 1, registro.eventos(Level.DEBUG).size(),
                    "una sola anotación por pasada, y solo si se recortó algo");
            assertEquals(List.of(), registro.eventos(Level.ERROR));
        }
        assertEquals(List.of(estados), repositorio.estadosPedidos);
    }

    /** sinInventarioNoSeConsultanNiSeReintentanLasLiberacionesPendientes verifica que el bloque se omite entero */
    @Test
    void sinInventarioNoSeConsultanNiSeReintentanLasLiberacionesPendientes() {
        repositorio.conLiberacion.add(rechazada());
        inventario.disponible = false;

        tareas.retomarDetenidas();

        assertEquals(0, repositorio.consultasDeLiberacion);
        assertEquals(List.of(), inventario.liberadas);
        assertEquals(1, repositorio.conLiberacion.size());

        inventario.disponible = true;
        inventario.respuestas.add(null);

        tareas.retomarDetenidas();

        assertEquals(1, repositorio.consultasDeLiberacion);
        assertEquals(1, inventario.liberadas.size(), "al volver Inventario se atiende en la pasada siguiente");
        assertEquals(0, repositorio.conLiberacion.size());
    }

    /** sinPagosSiSeReintentanLasLiberacionesPendientes verifica que liberar solo necesita a Inventario */
    @Test
    void sinPagosSiSeReintentanLasLiberacionesPendientes() {
        repositorio.conLiberacion.add(rechazada());
        inventario.respuestas.add(null);
        pagos.disponible = false;

        tareas.retomarDetenidas();

        assertEquals(1, repositorio.consultasDeLiberacion);
        assertEquals(1, inventario.liberadas.size());
    }

    /** unDestinoEnElMismoProcesoSiempreEstaDisponible verifica el valor por defecto de los puertos */
    @Test
    void unDestinoEnElMismoProcesoSiempreEstaDisponible() {
        List<UUID> cobradas = new ArrayList<>();
        CobrosDePagos enProceso = new CobrosDePagos() {
            @Override
            public void cobrar(Orden orden) {
                cobradas.add(orden.ordenId());
            }

            @Override
            public void revertir(UUID ordenId) {
            }
        };
        ReservasDeInventario reservasEnProceso = new ReservasDeInventario() {
            @Override
            public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void liberar(UUID reservaId) {
            }
        };
        OrquestadorDeCompra enElMismoProceso = new OrquestadorDeCompra(repositorio, reservasEnProceso, enProceso, null,
                Clock.fixed(AHORA, ZoneOffset.UTC));
        Orden orden = nueva();
        repositorio.pendientesDeCobro.add(orden);

        assertTrue(enProceso.disponible());
        assertTrue(reservasEnProceso.disponible());
        assertTrue(enElMismoProceso.pagosDisponibles());
        assertTrue(enElMismoProceso.inventarioDisponible());

        new TareasDeLaSaga(enElMismoProceso, Duration.ofSeconds(30)).pedirCobros();

        assertEquals(List.of(orden.ordenId()), cobradas);
    }

    /**
     * elCobroPedidoSigueLaTrazaDeLaOrden verifica que el cobro de una orden con traza guardada cuelga de ella y que
     * una orden sin traza empieza una nueva
     */
    @Test
    void elCobroPedidoSigueLaTrazaDeLaOrden() {
        Orden conTraza = nueva();
        Orden sinTraza = nueva();
        repositorio.pendientesDeCobro.addAll(List.of(conTraza, sinTraza));
        repositorio.trazas.put(conTraza.ordenId(), TrazasDePrueba.TRACEPARENT);

        try (TrazasDePrueba trazas = new TrazasDePrueba()) {
            new TareasDeLaSaga(saga, Duration.ofSeconds(30), trazas.sdk()).pedirCobros();

            List<SpanData> spans = trazas.terminados();
            assertEquals(2, spans.size());
            SpanData primero = spans.getFirst();
            assertEquals("pedirCobros", primero.getName());
            assertEquals(SpanKind.INTERNAL, primero.getKind());
            assertEquals(TrazasDePrueba.TRACE_ID, primero.getTraceId());
            assertEquals(TrazasDePrueba.SPAN_PADRE, primero.getParentSpanId());
            assertEquals(conTraza.ordenId().toString(),
                    primero.getAttributes().get(AttributeKey.stringKey("ticketera.orden.id")));
            assertFalse(spans.get(1).getParentSpanContext().isValid(), "sin traza guardada el span es raíz");
            assertFalse(spans.get(1).getTraceId().equals(TrazasDePrueba.TRACE_ID));
            assertEquals(List.of(TrazasDePrueba.TRACE_ID, spans.get(1).getTraceId()), pagos.trazas,
                    "Pagos se llama con el span de la tarea activo");
        }
    }

    /** unCobroSinRespuestaQuedaComoErrorEnElSpan verifica que el span marca la falla que no se registra en el log */
    @Test
    void unCobroSinRespuestaQuedaComoErrorEnElSpan() {
        Orden orden = nueva();
        repositorio.pendientesDeCobro.add(orden);
        pagos.fallas.put(orden.ordenId(), new PagosSinRespuesta("CobrarOrden", Status.Code.UNAVAILABLE,
                new IllegalStateException("caído")));

        try (TrazasDePrueba trazas = new TrazasDePrueba()) {
            new TareasDeLaSaga(saga, Duration.ofSeconds(30), trazas.sdk()).pedirCobros();

            assertEquals(StatusCode.ERROR, trazas.terminados().getFirst().getStatus().getStatusCode());
        }
    }

    /** rechazada arma una orden rechazada de prueba */
    private static Orden rechazada() {
        return nueva().pasarA(EstadoOrden.RECHAZADA);
    }

    /** nueva arma una orden de prueba que espera el cobro */
    private static Orden nueva() {
        return Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1",
                new Dinero("GTQ", 45_000), AHORA.plusSeconds(540), AHORA.minusSeconds(600));
    }

    /** valor lee el campo estructurado de un registro */
    private static Object valor(ILoggingEvent evento, String clave) {
        return evento.getKeyValuePairs().stream()
                .filter(par -> par.key.equals(clave))
                .map(par -> par.value)
                .findFirst()
                .orElseThrow(() -> new AssertionError("el registro no trae " + clave));
    }

    /**
     * PagosFalso anota las órdenes que le piden cobrar, falla las que le indica la prueba y puede dejar de estar
     * disponible, como un circuito que se abre, después de cierta cantidad de llamadas
     */
    private static final class PagosFalso implements CobrosDePagos {
        private final List<UUID> llamadas = new ArrayList<>();
        private final List<String> trazas = new ArrayList<>();
        private final Map<UUID, RuntimeException> fallas = new HashMap<>();
        private boolean disponible = true;
        private int abrirTrasLaLlamada = -1;

        /** disponible devuelve la disponibilidad que fijó la prueba */
        @Override
        public boolean disponible() {
            return disponible;
        }

        /** cobrar anota la orden y la traza activa, abre el circuito si toca y lanza la falla programada para ella */
        @Override
        public void cobrar(Orden orden) {
            llamadas.add(orden.ordenId());
            trazas.add(Span.current().getSpanContext().getTraceId());
            if (llamadas.size() == abrirTrasLaLlamada) {
                disponible = false;
            }
            RuntimeException falla = fallas.get(orden.ordenId());
            if (falla != null) {
                throw falla;
            }
        }

        /** revertir no se espera en estas pruebas, así que falla */
        @Override
        public void revertir(UUID ordenId) {
            throw new UnsupportedOperationException("estas pruebas no compensan");
        }
    }

    /**
     * InventarioFalso anota las reservas que le piden liberar y responde cada liberación con el siguiente elemento
     * de la lista: nulo si se hizo o la excepción que debe lanzar
     */
    private static final class InventarioFalso implements ReservasDeInventario {
        private final List<UUID> liberadas = new ArrayList<>();
        private final LinkedList<RuntimeException> respuestas = new LinkedList<>();
        private boolean disponible = true;

        /** disponible devuelve la disponibilidad que fijó la prueba */
        @Override
        public boolean disponible() {
            return disponible;
        }

        /** obtenerVigente no se espera en estas pruebas, así que falla */
        @Override
        public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
            throw new UnsupportedOperationException("estas pruebas no validan reservas");
        }

        /** confirmar no se espera en estas pruebas, así que falla */
        @Override
        public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
            throw new UnsupportedOperationException("estas pruebas no confirman reservas");
        }

        /** liberar anota la reserva y lanza la siguiente falla programada, si hay */
        @Override
        public void liberar(UUID reservaId) {
            liberadas.add(reservaId);
            RuntimeException falla = respuestas.pollFirst();
            if (falla != null) {
                throw falla;
            }
        }
    }

    /**
     * RepositorioFalso guarda las órdenes pendientes de cobro y de liberación que le pone la prueba, anota cuántas
     * veces las consultan y con qué estados se pide lo detenido
     */
    private static final class RepositorioFalso implements RepositorioOrdenes {
        private final List<Orden> pendientesDeCobro = new ArrayList<>();
        private final Map<UUID, String> trazas = new HashMap<>();
        private final List<Orden> conLiberacion = new ArrayList<>();
        private final List<Set<EstadoOrden>> estadosPedidos = new ArrayList<>();
        private int consultasDeCobro;
        private int consultasDeLiberacion;

        /** insertarSiNoExiste no se espera en estas pruebas, así que falla */
        @Override
        public boolean insertarSiNoExiste(Orden orden) {
            throw new UnsupportedOperationException();
        }

        /** buscar no encuentra ninguna orden */
        @Override
        public Optional<Orden> buscar(UUID ordenId) {
            return Optional.empty();
        }

        /** buscarPorReserva no se espera en estas pruebas, así que falla */
        @Override
        public Optional<Orden> buscarPorReserva(UUID reservaId) {
            throw new UnsupportedOperationException();
        }

        /** transicionar no se espera en estas pruebas, así que falla */
        @Override
        public boolean transicionar(UUID ordenId, EstadoOrden desde, EstadoOrden hacia, String motivo, Instant ahora) {
            throw new UnsupportedOperationException();
        }

        /** completar no se espera en estas pruebas, así que falla */
        @Override
        public boolean completar(UUID ordenId, String boletoId, Instant ahora) {
            throw new UnsupportedOperationException();
        }

        /** marcarCobroSolicitado saca la orden de las pendientes de cobro */
        @Override
        public void marcarCobroSolicitado(UUID ordenId, Instant ahora) {
            pendientesDeCobro.removeIf(orden -> orden.ordenId().equals(ordenId));
        }

        /** sinCobroSolicitado cuenta la consulta y devuelve las órdenes pendientes de cobro */
        @Override
        public List<Orden> sinCobroSolicitado(Instant ahora, int limite) {
            consultasDeCobro++;
            return List.copyOf(pendientesDeCobro);
        }

        /** detenidas anota los estados pedidos y no devuelve órdenes */
        @Override
        public List<Orden> detenidas(Instant sinCambiosDesde, int limite, Set<EstadoOrden> estados) {
            estadosPedidos.add(EnumSet.copyOf(estados));
            return List.of();
        }

        /** conLiberacionPendiente cuenta la consulta y devuelve las órdenes con liberación pendiente */
        @Override
        public List<Orden> conLiberacionPendiente(Instant sinCambiosDesde, int limite) {
            consultasDeLiberacion++;
            return List.copyOf(conLiberacion);
        }

        /** terminarLiberacion saca la orden de las pendientes de liberación */
        @Override
        public boolean terminarLiberacion(UUID ordenId, Instant ahora) {
            return conLiberacion.removeIf(orden -> orden.ordenId().equals(ordenId));
        }

        /** correlacion devuelve una correlación fija */
        @Override
        public Optional<String> correlacion(UUID ordenId) {
            return Optional.of("correlacion-de-prueba");
        }

        /** traza devuelve el traceparent que la prueba guardó para la orden */
        @Override
        public Optional<String> traza(UUID ordenId) {
            return Optional.ofNullable(trazas.get(ordenId));
        }
    }
}
