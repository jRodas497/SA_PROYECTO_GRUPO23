package ticketera.ordenes.adaptador.persistencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

/** Pasos de la Saga en PostgreSQL: transiciones condicionadas, historial y las consultas de las tareas. */
class PasosDeSagaJdbcTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00.123Z");

    private final JdbcClient jdbc = PostgresDePrueba.jdbc();
    private final OrdenesJdbc ordenes = new OrdenesJdbc(jdbc, () -> "correlacion-saga");

    private Orden guardada(Instant creada) {
        Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1",
                new Dinero("GTQ", 45_000), creada.plusSeconds(600), creada);
        ordenes.insertarSiNoExiste(orden);
        return orden;
    }

    private List<String> pasos(UUID ordenId) {
        return jdbc.sql("SELECT desde || '->' || hacia || ' ' || motivo || ' ' || correlation_id"
                        + " FROM ordenes.saga_pasos WHERE orden_id = ? ORDER BY id")
                .param(ordenId).query(String.class).list();
    }

    @Test
    void transicionarCambiaElEstadoYDejaElPasoEnElHistorial() {
        Orden orden = guardada(AHORA);

        assertTrue(ordenes.transicionar(orden.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO,
                "PAGO_APROBADO", AHORA.plusSeconds(1)));

        assertEquals(EstadoOrden.PAGO_APROBADO, ordenes.buscar(orden.ordenId()).orElseThrow().estado());
        assertEquals(List.of("PENDIENTE_PAGO->PAGO_APROBADO PAGO_APROBADO correlacion-saga"), pasos(orden.ordenId()));
    }

    @Test
    void siLaOrdenYaNoEstaEnElEstadoEsperadoNoCambiaNadaNiDejaPaso() {
        Orden orden = guardada(AHORA);
        ordenes.transicionar(orden.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.EXPIRADA, "RESERVA_EXPIRADA",
                AHORA);

        assertFalse(ordenes.transicionar(orden.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO,
                "PAGO_APROBADO", AHORA));

        assertEquals(EstadoOrden.EXPIRADA, ordenes.buscar(orden.ordenId()).orElseThrow().estado());
        assertEquals(1, pasos(orden.ordenId()).size());
    }

    @Test
    void veinteProcesosIntentanElMismoPasoYSoloUnoLoDa() throws Exception {
        Orden orden = guardada(AHORA);
        var salida = new CountDownLatch(1);
        int ganadores = 0;
        try (var hilos = Executors.newFixedThreadPool(20)) {
            List<Future<Boolean>> intentos = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                intentos.add(hilos.submit(() -> {
                    salida.await();
                    return ordenes.transicionar(orden.ordenId(), EstadoOrden.PENDIENTE_PAGO,
                            EstadoOrden.PAGO_APROBADO, "PAGO_APROBADO", AHORA);
                }));
            }
            salida.countDown();
            for (Future<Boolean> intento : intentos) {
                ganadores += intento.get() ? 1 : 0;
            }
        }

        assertEquals(1, ganadores);
        assertEquals(1, pasos(orden.ordenId()).size());
    }

    @Test
    void completarGuardaElBoletoSoloDesdePendienteBoleto() {
        Orden orden = guardada(AHORA);
        assertFalse(ordenes.completar(orden.ordenId(), "boleto-1", AHORA), "sin asiento vendido no se completa");
        ordenes.transicionar(orden.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO, "a", AHORA);
        ordenes.transicionar(orden.ordenId(), EstadoOrden.PAGO_APROBADO, EstadoOrden.CONFIRMANDO_ASIENTO, "b", AHORA);
        ordenes.transicionar(orden.ordenId(), EstadoOrden.CONFIRMANDO_ASIENTO, EstadoOrden.PENDIENTE_BOLETO, "c",
                AHORA);

        assertTrue(ordenes.completar(orden.ordenId(), "boleto-1", AHORA));

        Orden completada = ordenes.buscar(orden.ordenId()).orElseThrow();
        assertEquals(EstadoOrden.COMPLETADA, completada.estado());
        assertEquals("boleto-1", completada.boletoId());
        assertEquals("PENDIENTE_BOLETO->COMPLETADA BOLETO_EMITIDO correlacion-saga", pasos(orden.ordenId()).get(3));
        assertFalse(ordenes.completar(orden.ordenId(), "boleto-2", AHORA), "un boleto por orden");
    }

    @Test
    void laTablaRechazaUnaOrdenCompletadaSinBoleto() {
        Orden orden = guardada(AHORA);

        assertThrows(DataIntegrityViolationException.class, () -> jdbc.sql(
                "UPDATE ordenes.ordenes SET estado = 'COMPLETADA' WHERE orden_id = ?").param(orden.ordenId()).update());
    }

    @Test
    void lasOrdenesSinCobroPedidoSalenHastaQueSeAnotaElCobro() {
        Orden orden = guardada(AHORA.minusSeconds(3600));

        assertTrue(ids(ordenes.sinCobroSolicitado(AHORA.minusSeconds(3600), 1000)).contains(orden.ordenId()));

        ordenes.marcarCobroSolicitado(orden.ordenId(), AHORA);

        assertFalse(ids(ordenes.sinCobroSolicitado(AHORA.minusSeconds(3600), 1000)).contains(orden.ordenId()));
        assertEquals(AHORA, jdbc.sql("SELECT cobro_solicitado_en FROM ordenes.ordenes WHERE orden_id = ?")
                .param(orden.ordenId()).query(java.time.OffsetDateTime.class).single().toInstant());
    }

    @Test
    void detenidasSonLasQueEstanEnUnPasoIntermedioSinCambiosRecientes() {
        Orden vieja = guardada(AHORA);
        ordenes.transicionar(vieja.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO, "a",
                AHORA.minusSeconds(120));
        Orden reciente = guardada(AHORA);
        ordenes.transicionar(reciente.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO, "a", AHORA);
        Orden esperandoPago = guardada(AHORA.minusSeconds(3600));

        List<UUID> detenidas = ids(ordenes.detenidas(AHORA.minusSeconds(30), 1000, EstadoOrden.intermedios()));

        assertTrue(detenidas.contains(vieja.ordenId()));
        assertFalse(detenidas.contains(reciente.ordenId()), "puede estar en manos de un consumidor");
        assertFalse(detenidas.contains(esperandoPago.ordenId()), "PENDIENTE_PAGO espera un evento, no está detenida");
    }

    @Test
    void detenidasSoloDevuelveLosEstadosPedidosYElLoteSeLlenaConEllos() {
        Instant remoto = Instant.parse("2000-01-01T00:00:00Z");
        Orden aprobada = guardada(remoto);
        ordenes.transicionar(aprobada.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO, "a",
                remoto.plusSeconds(10));
        Orden boleto = guardada(remoto);
        ordenes.transicionar(boleto.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO, "a",
                remoto.plusSeconds(20));
        ordenes.transicionar(boleto.ordenId(), EstadoOrden.PAGO_APROBADO, EstadoOrden.CONFIRMANDO_ASIENTO, "b",
                remoto.plusSeconds(30));
        ordenes.transicionar(boleto.ordenId(), EstadoOrden.CONFIRMANDO_ASIENTO, EstadoOrden.PENDIENTE_BOLETO, "c",
                remoto.plusSeconds(40));

        List<UUID> soloBoleto = ids(ordenes.detenidas(AHORA.minusSeconds(30), 1,
                java.util.EnumSet.of(EstadoOrden.PENDIENTE_BOLETO)));

        assertEquals(List.of(boleto.ordenId()), soloBoleto,
                "la orden más antigua es otra, pero el filtro por estado va en la consulta y no en Java");
        assertTrue(ids(ordenes.detenidas(AHORA.minusSeconds(30), 1000,
                java.util.EnumSet.of(EstadoOrden.PAGO_APROBADO, EstadoOrden.COMPENSANDO)))
                .contains(aprobada.ordenId()));
        assertFalse(ids(ordenes.detenidas(AHORA.minusSeconds(30), 1000,
                java.util.EnumSet.of(EstadoOrden.PAGO_APROBADO, EstadoOrden.COMPENSANDO)))
                .contains(boleto.ordenId()));
    }

    @Test
    void detenidasSinEstadosNoConsultaYDevuelveVacio() {
        guardada(AHORA);

        assertEquals(List.of(), ordenes.detenidas(AHORA.minusSeconds(30), 1000, java.util.Set.of()));
    }

    @Test
    void sinCorrelacionElPasoSeGuardaIgual() {
        OrdenesJdbc sinCorrelacion = new OrdenesJdbc(jdbc);
        Orden orden = guardada(AHORA);

        assertTrue(sinCorrelacion.transicionar(orden.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.RECHAZADA,
                "PAGO_RECHAZADO:TARJETA_RECHAZADA", AHORA));

        assertTrue(jdbc.sql("SELECT correlation_id IS NULL FROM ordenes.saga_pasos WHERE orden_id = ?")
                .param(orden.ordenId()).query(Boolean.class).single());
    }

    @Test
    void laOrdenGuardaLaCorrelacionDeLaPeticionQueLaCreo() {
        Orden orden = guardada(AHORA);

        assertEquals(java.util.Optional.of("correlacion-saga"), ordenes.correlacion(orden.ordenId()));
        assertEquals(java.util.Optional.empty(), new OrdenesJdbc(jdbc).correlacion(UUID.randomUUID()));
    }

    /** laOrdenGuardaLaTrazaDeLaPeticionQueLaCreo verifica que la traza se guarda una vez y solo si hay una activa */
    @Test
    void laOrdenGuardaLaTrazaDeLaPeticionQueLaCreo() {
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        OrdenesJdbc conTraza = new OrdenesJdbc(jdbc, () -> "correlacion-saga", () -> traceparent);
        Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1",
                new Dinero("GTQ", 45_000), AHORA.plusSeconds(600), AHORA);

        assertTrue(conTraza.insertarSiNoExiste(orden));
        assertFalse(conTraza.insertarSiNoExiste(orden), "la segunda vez no inserta ni falla por la traza");

        assertEquals(java.util.Optional.of(traceparent), conTraza.traza(orden.ordenId()));
        assertEquals(java.util.Optional.empty(), ordenes.traza(guardada(AHORA).ordenId()),
                "sin traza activa no hay fila");
    }

    /** unaReservaVencidaNoSalePorCobrarNiOcupaElLote verifica que el vencimiento se filtra en la consulta */
    @Test
    void unaReservaVencidaNoSalePorCobrarNiOcupaElLote() {
        Instant origen = Instant.parse("2001-01-01T00:00:00Z");
        Orden vencida = guardada(origen);
        Orden justoAhora = guardada(origen.plusSeconds(5));
        Orden vigente = guardada(origen.plusSeconds(10));
        Instant ahora = origen.plusSeconds(605);
        assertEquals(ahora, justoAhora.reservaExpiraEn(), "vence exactamente ahora");

        List<UUID> primeraDelLote = ids(ordenes.sinCobroSolicitado(ahora, 1));
        List<UUID> todas = ids(ordenes.sinCobroSolicitado(ahora, 1000));

        assertEquals(List.of(vigente.ordenId()), primeraDelLote,
                "las vencidas, que son las más antiguas, no ocupan el lote");
        assertFalse(todas.contains(vencida.ordenId()));
        assertFalse(todas.contains(justoAhora.ordenId()), "una reserva que vence ahora ya no se cobra");
        assertTrue(todas.contains(vigente.ordenId()));
    }

    /** laBanderaDeLiberacionSeEnciendeEnLaMismaSentenciaQuePasaARechazada verifica la bandera en cada transición */
    @Test
    void laBanderaDeLiberacionSeEnciendeEnLaMismaSentenciaQuePasaARechazada() {
        Orden rechazada = guardada(AHORA);
        Orden aprobada = guardada(AHORA);

        ordenes.transicionar(rechazada.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.RECHAZADA, "PAGO_RECHAZADO:x",
                AHORA);
        ordenes.transicionar(aprobada.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.PAGO_APROBADO, "PAGO_APROBADO",
                AHORA);

        assertTrue(bandera(rechazada.ordenId()));
        assertFalse(bandera(aprobada.ordenId()));
    }

    /** laConsultaEncuentraLasPendientesYTerminarLaLiberacionLasApaga verifica la consulta y el apagado */
    @Test
    void laConsultaEncuentraLasPendientesYTerminarLaLiberacionLasApaga() {
        Orden vieja = guardada(AHORA);
        ordenes.transicionar(vieja.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.RECHAZADA, "a",
                AHORA.minusSeconds(120));
        Orden reciente = guardada(AHORA);
        ordenes.transicionar(reciente.ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.RECHAZADA, "a", AHORA);

        List<UUID> pendientes = ids(ordenes.conLiberacionPendiente(AHORA.minusSeconds(30), 1000));

        assertTrue(pendientes.contains(vieja.ordenId()));
        assertFalse(pendientes.contains(reciente.ordenId()), "puede estar en manos de un consumidor");
        assertTrue(ordenes.terminarLiberacion(vieja.ordenId(), AHORA));
        assertFalse(bandera(vieja.ordenId()));
        assertFalse(ids(ordenes.conLiberacionPendiente(AHORA.minusSeconds(30), 1000)).contains(vieja.ordenId()));
        assertFalse(ordenes.terminarLiberacion(vieja.ordenId(), AHORA), "apagarla otra vez no hace nada");
    }

    /** laTablaRechazaLaBanderaFueraDeRechazada verifica el CHECK de la bandera */
    @Test
    void laTablaRechazaLaBanderaFueraDeRechazada() {
        Orden orden = guardada(AHORA);

        assertThrows(DataIntegrityViolationException.class, () -> jdbc.sql(
                "UPDATE ordenes.ordenes SET liberacion_pendiente = true WHERE orden_id = ?")
                .param(orden.ordenId()).update());
    }

    /** bandera lee si la orden tiene la liberación del asiento pendiente */
    private boolean bandera(UUID ordenId) {
        return jdbc.sql("SELECT liberacion_pendiente FROM ordenes.ordenes WHERE orden_id = ?")
                .param(ordenId).query(Boolean.class).single();
    }

    private static List<UUID> ids(List<Orden> lista) {
        return lista.stream().map(Orden::ordenId).toList();
    }
}
