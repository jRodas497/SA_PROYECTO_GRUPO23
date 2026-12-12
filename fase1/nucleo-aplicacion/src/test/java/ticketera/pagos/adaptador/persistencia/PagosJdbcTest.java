package ticketera.pagos.adaptador.persistencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
import ticketera.pagos.aplicacion.CobrarOrden;
import ticketera.pagos.aplicacion.CobrarOrden.SolicitudDeCobro;
import ticketera.pagos.dominio.EstadoPago;
import ticketera.pagos.dominio.ModoDeCobro;
import ticketera.pagos.dominio.Pago;
import ticketera.pagos.dominio.PagoAprobado;
import ticketera.pagos.dominio.PagoRechazado;
import tools.jackson.databind.json.JsonMapper;

class PagosJdbcTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00.250Z");
    private static final Duration RETRASO = Duration.ofSeconds(630);

    private final JdbcClient jdbc = PostgresDePrueba.jdbc();
    private final PagosJdbc pagos = new PagosJdbc(jdbc);

    private static Pago pago(ModoDeCobro modo) {
        return Pago.cobrar(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 45_000, "GTQ", modo, RETRASO,
                AHORA);
    }

    @Test
    void guardaYLeeCadaTipoDePago() {
        for (ModoDeCobro modo : ModoDeCobro.values()) {
            Pago pago = pago(modo);
            assertTrue(pagos.insertarSiNoExiste(pago));
            assertEquals(Optional.of(pago), pagos.buscarPorOrden(pago.ordenId()));
        }
        assertEquals(Optional.empty(), pagos.buscarPorOrden(UUID.randomUUID()));
    }

    @Test
    void unaOrdenTieneUnSoloPago() {
        Pago primero = pago(ModoDeCobro.APROBAR);
        pagos.insertarSiNoExiste(primero);
        Pago otro = new Pago(UUID.randomUUID(), primero.ordenId(), primero.reservaId(), 1, "GTQ",
                EstadoPago.APROBADO, null, null, AHORA);

        assertFalse(pagos.insertarSiNoExiste(otro));
        assertEquals(Optional.of(primero), pagos.buscarPorOrden(primero.ordenId()));
    }

    @Test
    void unPagoPendienteSeApruebaUnaSolaVezCuandoLlegaSuHora() {
        Pago tarde = pago(ModoDeCobro.APROBAR_TARDE);
        pagos.insertarSiNoExiste(tarde);

        assertFalse(pagos.pendientesPorAprobar(AHORA.plus(RETRASO).minusSeconds(1), 1000).contains(tarde));
        assertTrue(pagos.pendientesPorAprobar(AHORA.plus(RETRASO), 1000).contains(tarde));

        assertTrue(pagos.aprobarSiPendiente(tarde.pagoId(), AHORA.plus(RETRASO)));
        assertFalse(pagos.aprobarSiPendiente(tarde.pagoId(), AHORA.plus(RETRASO)));
        assertEquals(EstadoPago.APROBADO, pagos.buscarPorOrden(tarde.ordenId()).orElseThrow().estado());
        assertFalse(pagos.pendientesPorAprobar(AHORA.plus(RETRASO), 1000).stream()
                .anyMatch(p -> p.pagoId().equals(tarde.pagoId())));
    }

    @Test
    void soloUnPagoAprobadoSeRevierte() {
        Pago aprobado = pago(ModoDeCobro.APROBAR);
        Pago rechazado = pago(ModoDeCobro.RECHAZAR);
        pagos.insertarSiNoExiste(aprobado);
        pagos.insertarSiNoExiste(rechazado);

        assertTrue(pagos.revertirSiAprobado(aprobado.ordenId(), AHORA));
        assertFalse(pagos.revertirSiAprobado(aprobado.ordenId(), AHORA));
        assertFalse(pagos.revertirSiAprobado(rechazado.ordenId(), AHORA));
        assertEquals(EstadoPago.REVERTIDO, pagos.buscarPorOrden(aprobado.ordenId()).orElseThrow().estado());
    }

    @Test
    void laOutboxGuardaLosEventosConLosCamposDeSusEsquemasAvro() throws Exception {
        OutboxJdbc outbox = new OutboxJdbc(jdbc, () -> "correlacion-pagos");
        Pago aprobado = pago(ModoDeCobro.APROBAR);
        Pago rechazado = pago(ModoDeCobro.RECHAZAR_FONDOS);

        outbox.registrar(PagoAprobado.de(aprobado, AHORA));
        outbox.registrar(PagoRechazado.de(rechazado, AHORA));

        Map<?, ?> deAprobado = revisar(aprobado, "PagoAprobado", "pago-aprobado");
        assertEquals(45_000, ((Number) deAprobado.get("montoCentavos")).longValue());
        assertEquals("GTQ", deAprobado.get("moneda"));
        assertEquals(AHORA.toEpochMilli(), ((Number) deAprobado.get("occurredAt")).longValue());
        Map<?, ?> deRechazado = revisar(rechazado, "PagoRechazado", "pago-rechazado");
        assertEquals("FONDOS_INSUFICIENTES", deRechazado.get("motivo"));
    }

    @Test
    void veinteCobrosSimultaneosDeLaMismaOrdenDejanUnPagoYUnEvento() throws Exception {
        UUID orden = UUID.randomUUID();
        UUID reserva = UUID.randomUUID();
        CobrarOrden cobrar = new CobrarOrden(pagos, new OutboxJdbc(jdbc, () -> null), PostgresDePrueba.transacciones(),
                ModoDeCobro.APROBAR, RETRASO, Clock.fixed(AHORA, ZoneOffset.UTC));
        Callable<UUID> cobro = () -> cobrar.ejecutar(new SolicitudDeCobro(orden, reserva, 45_000, "GTQ")).pagoId();

        Set<UUID> pagosDevueltos = new HashSet<>();
        try (ExecutorService hilos = Executors.newFixedThreadPool(20)) {
            List<Future<UUID>> resultados = IntStream.range(0, 20).mapToObj(i -> hilos.submit(cobro)).toList();
            for (Future<UUID> resultado : resultados) {
                pagosDevueltos.add(resultado.get());
            }
        }

        assertEquals(1, pagosDevueltos.size());
        assertEquals(1, jdbc.sql("SELECT count(*) FROM pagos.pagos WHERE orden_id = ?")
                .param(orden).query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT count(*) FROM pagos.outbox WHERE tipo_evento = 'PagoAprobado'"
                + " AND payload->>'ordenId' = ?").param(orden.toString()).query(Integer.class).single());
    }

    /** revisar comprueba la fila de la Outbox del pago y que su payload tenga exactamente los campos del .avsc */
    private Map<?, ?> revisar(Pago pago, String tipo, String topico) throws Exception {
        Map<String, Object> fila = jdbc.sql("SELECT tipo_evento, topico, clave, payload::text AS payload,"
                + " correlation_id FROM pagos.outbox WHERE payload->>'pagoId' = ?")
                .param(pago.pagoId().toString()).query().singleRow();
        assertEquals(tipo, fila.get("tipo_evento"));
        assertEquals(topico, fila.get("topico"));
        assertEquals(pago.reservaId().toString(), fila.get("clave"));
        assertEquals("correlacion-pagos", fila.get("correlation_id"));

        Map<?, ?> payload = JSON.readValue((String) fila.get("payload"), Map.class);
        Map<?, ?> esquema = JSON.readValue(Path.of("..", "avro", tipo + ".avsc").toFile(), Map.class);
        Set<Object> campos = new HashSet<>();
        for (Object campo : (List<?>) esquema.get("fields")) {
            campos.add(((Map<?, ?>) campo).get("name"));
        }
        assertEquals(campos, payload.keySet());
        assertEquals(pago.ordenId().toString(), payload.get("ordenId"));
        return payload;
    }
}
