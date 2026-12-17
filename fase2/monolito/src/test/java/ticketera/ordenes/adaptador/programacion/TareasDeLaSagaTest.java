package ticketera.ordenes.adaptador.programacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.seguridad.RegistroCapturado;

/** TareasDeLaSagaTest comprueba qué hace la recuperación con las liberaciones pendientes y qué registra */
class TareasDeLaSagaTest {

    private static final Instant AHORA = Instant.parse("2026-12-16T20:00:00Z");

    private final OrquestadorFalso saga = new OrquestadorFalso();
    private final TareasDeLaSaga tareas = new TareasDeLaSaga(saga, Duration.ofSeconds(30));

    /** unaLiberacionAbandonadaSeRegistraComoErrorUnaSolaVez verifica el único registro de una orden sin arreglo */
    @Test
    void unaLiberacionAbandonadaSeRegistraComoErrorUnaSolaVez() {
        Orden orden = rechazada();
        saga.pendientes.add(orden);
        saga.resultados.add(OrquestadorDeCompra.ResultadoLiberacion.ABANDONADA);

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();
            tareas.retomarDetenidas();

            List<ILoggingEvent> errores = registro.eventos(Level.ERROR);
            assertEquals(1, errores.size());
            assertEquals("LIBERACION_ABANDONADA", valor(errores.getFirst(), "resultado"));
            assertEquals(orden.ordenId(), valor(errores.getFirst(), "ordenId"));
        }
        assertEquals(1, saga.reintentadas.size(), "la bandera se apagó, la pasada siguiente no la ve");
    }

    /** unaLiberacionHechaNoRegistraErrores verifica que liberar es una operación normal */
    @Test
    void unaLiberacionHechaNoRegistraErrores() {
        Orden orden = rechazada();
        saga.pendientes.add(orden);
        saga.resultados.add(OrquestadorDeCompra.ResultadoLiberacion.LIBERADA);

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();

            assertEquals(List.of(), registro.eventos(Level.ERROR));
            assertEquals("LIBERADA", valor(registro.eventos(Level.INFO).getFirst(), "resultado"));
        }
        assertEquals(List.of(orden.ordenId()), saga.reintentadas);
    }

    /** siInventarioNoRespondeLaLiberacionSeReintentaEnLaPasadaSiguiente verifica que una falla no frena a las demás */
    @Test
    void siInventarioNoRespondeLaLiberacionSeReintentaEnLaPasadaSiguiente() {
        Orden sinRespuesta = rechazada();
        Orden otra = rechazada();
        saga.pendientes.add(sinRespuesta);
        saga.pendientes.add(otra);
        saga.resultados.add(null);
        saga.resultados.add(OrquestadorDeCompra.ResultadoLiberacion.LIBERADA);

        try (RegistroCapturado registro = new RegistroCapturado(TareasDeLaSaga.class.getName())) {
            tareas.retomarDetenidas();

            List<ILoggingEvent> errores = registro.eventos(Level.ERROR);
            assertEquals(1, errores.size());
            assertEquals("REINTENTO", valor(errores.getFirst(), "resultado"));
            assertEquals(sinRespuesta.ordenId(), valor(errores.getFirst(), "ordenId"));
        }
        assertEquals(List.of(sinRespuesta.ordenId(), otra.ordenId()), saga.reintentadas);
        assertTrue(saga.pendientes.contains(sinRespuesta), "sigue pendiente para la pasada siguiente");
        assertTrue(!saga.pendientes.contains(otra));
    }

    /** rechazada arma una orden rechazada de prueba */
    private static Orden rechazada() {
        Orden nueva = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1",
                new Dinero("GTQ", 45_000), AHORA.plusSeconds(540), AHORA.minusSeconds(600));
        return nueva.pasarA(EstadoOrden.RECHAZADA);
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
     * OrquestadorFalso devuelve las órdenes pendientes que le pone la prueba y responde cada reintento con el
     * siguiente resultado de la lista; un resultado nulo simula que Inventario no respondió
     */
    private static final class OrquestadorFalso extends OrquestadorDeCompra {
        private final List<Orden> pendientes = new ArrayList<>();
        private final List<ResultadoLiberacion> resultados = new ArrayList<>();
        private final List<UUID> reintentadas = new ArrayList<>();

        OrquestadorFalso() {
            super(null, null, null, null, Clock.fixed(AHORA, ZoneOffset.UTC));
        }

        @Override
        public Optional<String> correlacionDe(UUID ordenId) {
            return Optional.of("correlacion-de-prueba");
        }

        @Override
        public List<Orden> detenidas(Duration sinCambios, int limite) {
            return List.of();
        }

        @Override
        public List<Orden> conLiberacionPendiente(Duration sinCambios, int limite) {
            return List.copyOf(pendientes);
        }

        @Override
        public ResultadoLiberacion reintentarLiberacion(Orden orden) {
            reintentadas.add(orden.ordenId());
            ResultadoLiberacion resultado = resultados.removeFirst();
            if (resultado == null) {
                throw new IllegalStateException("Inventario no responde");
            }
            pendientes.remove(orden);
            return resultado;
        }
    }
}
