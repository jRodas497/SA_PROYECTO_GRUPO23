package ticketera.ordenes.adaptador.persistencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.ordenes.aplicacion.CrearOrden;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.ReservaVigente;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.Orden;
import ticketera.ordenes.dominio.OrdenCreada;
import tools.jackson.databind.json.JsonMapper;

class OrdenesJdbcTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant AHORA = Instant.parse("2026-12-11T20:00:00.123Z");
    private static final Dinero PRECIO = new Dinero("GTQ", 45_000);

    private final JdbcClient jdbc = PostgresDePrueba.jdbc();
    private final OrdenesJdbc ordenes = new OrdenesJdbc(jdbc);

    private static Orden nueva(UUID reservaId) {
        return Orden.nueva(UUID.randomUUID(), reservaId, "comprador-1", "clave-1", "evento-1", "A-1-1", PRECIO,
                AHORA.plusSeconds(540), AHORA);
    }

    @Test
    void guardaYLeeLaOrdenCompleta() {
        Orden orden = nueva(UUID.randomUUID());

        assertTrue(ordenes.insertarSiNoExiste(orden));

        assertEquals(Optional.of(orden), ordenes.buscar(orden.ordenId()));
        assertEquals(Optional.of(orden), ordenes.buscarPorReserva(orden.reservaId()));
        assertEquals(Optional.empty(), ordenes.buscar(UUID.randomUUID()));
    }

    @Test
    void unaReservaTieneUnaSolaOrden() {
        UUID reservaId = UUID.randomUUID();
        Orden primera = nueva(reservaId);
        ordenes.insertarSiNoExiste(primera);

        assertFalse(ordenes.insertarSiNoExiste(nueva(reservaId)));

        assertEquals(1, jdbc.sql("SELECT count(*) FROM ordenes.ordenes WHERE reserva_id = ?")
                .param(reservaId).query(Integer.class).single());
        assertEquals(Optional.of(primera), ordenes.buscarPorReserva(reservaId));
    }

    @Test
    void laOutboxGuardaOrdenCreadaConLosCamposDeSuEsquemaAvro() throws Exception {
        Orden orden = nueva(UUID.randomUUID());
        OutboxJdbc outbox = new OutboxJdbc(jdbc, () -> "correlacion-1");

        outbox.registrar(OrdenCreada.de(orden));

        Map<String, Object> fila = jdbc.sql("SELECT tipo_evento, topico, clave, payload::text AS payload,"
                + " correlation_id FROM ordenes.outbox WHERE clave = ?")
                .param(orden.reservaId().toString()).query().singleRow();
        assertEquals("OrdenCreada", fila.get("tipo_evento"));
        assertEquals("orden-creada", fila.get("topico"));
        assertEquals("correlacion-1", fila.get("correlation_id"));

        Map<?, ?> payload = JSON.readValue((String) fila.get("payload"), Map.class);
        Map<?, ?> esquema = JSON.readValue(Path.of("..", "avro", "OrdenCreada.avsc").toFile(), Map.class);
        Set<Object> campos = new HashSet<>();
        for (Object campo : (List<?>) esquema.get("fields")) {
            campos.add(((Map<?, ?>) campo).get("name"));
        }
        assertEquals(campos, payload.keySet());
        assertEquals(orden.ordenId().toString(), payload.get("ordenId"));
        assertEquals("comprador-1", payload.get("compradorId"));
        assertEquals(45_000, ((Number) payload.get("montoCentavos")).longValue());
        assertEquals("GTQ", payload.get("moneda"));
        assertEquals(AHORA.toEpochMilli(), ((Number) payload.get("occurredAt")).longValue());
    }

    @Test
    void siLaTransaccionFallaNoQuedaNiLaOrdenNiSuEvento() {
        Orden orden = nueva(UUID.randomUUID());
        OutboxJdbc outbox = new OutboxJdbc(jdbc, () -> null);

        assertThrows(IllegalStateException.class, () -> PostgresDePrueba.transacciones().ejecutar(() -> {
            ordenes.insertarSiNoExiste(orden);
            outbox.registrar(OrdenCreada.de(orden));
            throw new IllegalStateException("falla después de escribir");
        }));

        assertEquals(Optional.empty(), ordenes.buscar(orden.ordenId()));
        assertEquals(0, jdbc.sql("SELECT count(*) FROM ordenes.outbox WHERE clave = ?")
                .param(orden.reservaId().toString()).query(Integer.class).single());
    }

    @Test
    void veinteCrearOrdenSimultaneosDeLaMismaReservaDejanUnaOrdenYUnEvento() throws Exception {
        UUID reservaId = UUID.randomUUID();
        Instant vence = AHORA.plusSeconds(540).truncatedTo(ChronoUnit.MILLIS);
        CrearOrden crearOrden = new CrearOrden(new ReservasDeInventario() {
                    @Override
                    public ReservaVigente obtenerVigente(UUID id, String comprador) {
                        return new ReservaVigente(id, "evento-1", "A-1-1", "vip", vence);
                    }

                    @Override
                    public Confirmacion confirmar(UUID reserva, UUID orden) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public void liberar(UUID reserva) {
                        throw new UnsupportedOperationException();
                    }
                },
                (evento, zona) -> Optional.of(PRECIO),
                ordenes, new OutboxJdbc(jdbc, () -> null), PostgresDePrueba.transacciones(),
                Clock.fixed(AHORA, ZoneOffset.UTC));
        Callable<UUID> pedido = () -> crearOrden.ejecutar(
                new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1")).ordenId();

        Set<UUID> ordenesDevueltas = new HashSet<>();
        try (ExecutorService hilos = Executors.newFixedThreadPool(20)) {
            List<Future<UUID>> resultados = IntStream.range(0, 20).mapToObj(i -> hilos.submit(pedido)).toList();
            for (Future<UUID> resultado : resultados) {
                ordenesDevueltas.add(resultado.get());
            }
        }

        assertEquals(1, ordenesDevueltas.size());
        assertEquals(1, jdbc.sql("SELECT count(*) FROM ordenes.ordenes WHERE reserva_id = ?")
                .param(reservaId).query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT count(*) FROM ordenes.outbox WHERE clave = ?")
                .param(reservaId.toString()).query(Integer.class).single());
    }
}
