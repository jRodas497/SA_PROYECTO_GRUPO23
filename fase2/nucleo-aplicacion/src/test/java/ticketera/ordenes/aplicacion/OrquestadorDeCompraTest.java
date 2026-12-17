package ticketera.ordenes.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra.ResultadoLiberacion;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

class OrquestadorDeCompraTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T20:00:00Z");

    private final OrdenesEnMemoria ordenes = new OrdenesEnMemoria();
    private final InventarioDeLaSaga inventario = new InventarioDeLaSaga();
    private final PagosDeLaSaga pagos = new PagosDeLaSaga();
    private final NotificacionesDeLaSaga notificaciones = new NotificacionesDeLaSaga();
    private final OrquestadorDeCompra saga = new OrquestadorDeCompra(ordenes, inventario, pagos, notificaciones,
            Clock.fixed(AHORA, ZoneOffset.UTC));

    private Orden ordenNueva() {
        Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1",
                "A-1-1", new Dinero("GTQ", 80_000), AHORA.plusSeconds(540), AHORA.minusSeconds(60));
        ordenes.insertarSiNoExiste(orden);
        return orden;
    }

    /** ordenConReservaHasta guarda una orden nueva cuya reserva vence en el instante indicado */
    private Orden ordenConReservaHasta(Instant vence) {
        Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1", "evento-1",
                "A-1-1", new Dinero("GTQ", 80_000), vence, AHORA.minusSeconds(600));
        ordenes.insertarSiNoExiste(orden);
        return orden;
    }

    private EstadoOrden estado(Orden orden) {
        return ordenes.buscar(orden.ordenId()).orElseThrow().estado();
    }

    @Test
    void solicitarCobroPideElCobroUnaVezYLoAnota() {
        Orden orden = ordenNueva();
        assertEquals(List.of(orden), saga.pendientesDeCobro(10));

        saga.solicitarCobro(orden);

        assertEquals(List.of(orden.ordenId()), pagos.cobradas);
        assertEquals(List.of(), saga.pendientesDeCobro(10), "el cobro ya pedido no se vuelve a pedir");
        assertEquals(EstadoOrden.PENDIENTE_PAGO, estado(orden), "la respuesta llega después, como evento");
    }

    /** unaOrdenConLaReservaVencidaNoSeCobra verifica que la reserva vencida o por vencer ahora no se pide a Pagos */
    @Test
    void unaOrdenConLaReservaVencidaNoSeCobra() {
        Orden vigente = ordenNueva();
        Orden vencida = ordenConReservaHasta(AHORA.minusSeconds(1));
        Orden venceAhora = ordenConReservaHasta(AHORA);

        List<Orden> pendientes = saga.pendientesDeCobro(10);

        assertEquals(List.of(vigente), pendientes);
        pendientes.forEach(saga::solicitarCobro);
        assertEquals(List.of(vigente.ordenId()), pagos.cobradas);
        assertEquals(EstadoOrden.PENDIENTE_PAGO, estado(vencida), "espera el evento de expiración");
        assertEquals(EstadoOrden.PENDIENTE_PAGO, estado(venceAhora), "espera el evento de expiración");
    }

    @Test
    void conElPagoAprobadoConfirmaElAsientoEmiteElBoletoYCompleta() {
        Orden orden = ordenNueva();

        assertEquals(Optional.of(EstadoOrden.COMPLETADA), saga.alAprobarPago(orden.ordenId()));

        Orden completada = ordenes.buscar(orden.ordenId()).orElseThrow();
        assertEquals("boleto-" + orden.ordenId(), completada.boletoId());
        assertEquals(List.of(orden.reservaId()), inventario.confirmadas);
        assertEquals(List.of(orden.ordenId()), notificaciones.emitidas);
        assertEquals(List.of(
                "PENDIENTE_PAGO->PAGO_APROBADO PAGO_APROBADO",
                "PAGO_APROBADO->CONFIRMANDO_ASIENTO CONFIRMAR_ASIENTO",
                "CONFIRMANDO_ASIENTO->PENDIENTE_BOLETO ASIENTO_VENDIDO",
                "PENDIENTE_BOLETO->COMPLETADA BOLETO_EMITIDO"), ordenes.historial(orden.ordenId()));
    }

    @Test
    void elBoletoSePideSoloDespuesDeVenderElAsiento() {
        Orden orden = ordenNueva();
        inventario.respuesta = ReservasDeInventario.Confirmacion.NO_VIGENTE;

        assertEquals(Optional.of(EstadoOrden.COMPENSADA), saga.alAprobarPago(orden.ordenId()));

        assertEquals(List.of(), notificaciones.emitidas, "sin asiento vendido no hay boleto");
        assertEquals(List.of(orden.ordenId()), pagos.revertidas);
        assertEquals(List.of(orden.reservaId()), inventario.liberadas);
        assertNull(ordenes.buscar(orden.ordenId()).orElseThrow().boletoId());
        assertTrue(ordenes.historial(orden.ordenId())
                .contains("CONFIRMANDO_ASIENTO->COMPENSANDO RESERVA_NO_VIGENTE"));
    }

    @Test
    void unPagoQueLlegaConLaOrdenExpiradaSeRevierteSinTocarElAsiento() {
        Orden orden = ordenNueva();
        saga.alExpirarReserva(orden.reservaId());
        assertEquals(EstadoOrden.EXPIRADA, estado(orden));

        assertEquals(Optional.of(EstadoOrden.COMPENSADA), saga.alAprobarPago(orden.ordenId()));

        assertEquals(List.of(), inventario.confirmadas, "una orden expirada no intenta vender el asiento");
        assertEquals(List.of(orden.ordenId()), pagos.revertidas);
        assertEquals(List.of(), notificaciones.emitidas);
        assertEquals(List.of(
                "PENDIENTE_PAGO->EXPIRADA RESERVA_EXPIRADA",
                "EXPIRADA->COMPENSANDO PAGO_TARDIO",
                "COMPENSANDO->COMPENSADA PAGO_REVERTIDO"), ordenes.historial(orden.ordenId()));
    }

    @Test
    void elPagoAprobadoRepetidoNoRepiteNingunPaso() {
        Orden orden = ordenNueva();
        saga.alAprobarPago(orden.ordenId());

        assertEquals(Optional.of(EstadoOrden.COMPLETADA), saga.alAprobarPago(orden.ordenId()));

        assertEquals(1, inventario.confirmadas.size());
        assertEquals(1, notificaciones.emitidas.size());
        assertEquals(4, ordenes.historial(orden.ordenId()).size());
    }

    @Test
    void conElPagoRechazadoLiberaElAsientoYRechazaLaOrden() {
        Orden orden = ordenNueva();

        assertEquals(Optional.of(EstadoOrden.RECHAZADA), saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));

        assertEquals(List.of(orden.reservaId()), inventario.liberadas);
        assertEquals(List.of("PENDIENTE_PAGO->RECHAZADA PAGO_RECHAZADO:TARJETA_RECHAZADA"),
                ordenes.historial(orden.ordenId()));
        assertEquals(Optional.of(EstadoOrden.RECHAZADA), saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));
        assertEquals(1, inventario.liberadas.size(), "el rechazo repetido no vuelve a liberar");
        assertFalse(ordenes.liberacionPendiente(orden.ordenId()), "liberado el asiento, nada queda pendiente");
    }

    /** elRechazoQuedaGuardadoAunqueInventarioNoResponda verifica que el estado se guarda antes de liberar */
    @Test
    void elRechazoQuedaGuardadoAunqueInventarioNoResponda() {
        Orden orden = ordenNueva();
        inventario.falla = new IllegalStateException("Inventario no responde");

        assertThrows(IllegalStateException.class, () -> saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));

        assertEquals(EstadoOrden.RECHAZADA, estado(orden));
        assertTrue(ordenes.liberacionPendiente(orden.ordenId()));
        assertEquals(List.of("PENDIENTE_PAGO->RECHAZADA PAGO_RECHAZADO:TARJETA_RECHAZADA"),
                ordenes.historial(orden.ordenId()));
    }

    /** laLiberacionPendienteSeReintentaYSeApaga verifica la recuperación a los 30 s sin cambios */
    @Test
    void laLiberacionPendienteSeReintentaYSeApaga() {
        Orden orden = ordenNueva();
        inventario.falla = new IllegalStateException("Inventario no responde");
        assertThrows(IllegalStateException.class, () -> saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));
        assertEquals(List.of(), saga.conLiberacionPendiente(Duration.ofSeconds(30), 10),
                "recién rechazada puede estar en manos del consumidor");
        ordenes.envejecer(orden.ordenId(), AHORA.minusSeconds(120));
        inventario.falla = null;

        List<Orden> pendientes = saga.conLiberacionPendiente(Duration.ofSeconds(30), 10);

        assertEquals(List.of(orden.ordenId()), pendientes.stream().map(Orden::ordenId).toList());
        assertEquals(ResultadoLiberacion.LIBERADA, saga.reintentarLiberacion(pendientes.getFirst()));
        assertEquals(List.of(orden.reservaId()), inventario.liberadas);
        assertFalse(ordenes.liberacionPendiente(orden.ordenId()));
        assertEquals(List.of(), saga.conLiberacionPendiente(Duration.ofSeconds(30), 10));
    }

    /** laLiberacionYaAplicadaSeRepiteSinEfectoDoble verifica la respuesta perdida de una liberación que sí ocurrió */
    @Test
    void laLiberacionYaAplicadaSeRepiteSinEfectoDoble() {
        Orden orden = ordenNueva();
        inventario.perderRespuesta = true;
        assertThrows(IllegalStateException.class, () -> saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));
        assertTrue(ordenes.liberacionPendiente(orden.ordenId()));

        assertEquals(ResultadoLiberacion.LIBERADA, saga.reintentarLiberacion(ordenes.buscar(orden.ordenId()).orElseThrow()));

        assertEquals(List.of(orden.reservaId(), orden.reservaId()), inventario.liberadas);
        assertEquals(1, ordenes.historial(orden.ordenId()).size(), "el rechazo se guarda una sola vez");
        assertFalse(ordenes.liberacionPendiente(orden.ordenId()));
    }

    /** unaLiberacionSinArregloSeAbandonaUnaVez verifica que NO_ENCONTRADO y TRANSICION_INVALIDA no se reintentan */
    @ParameterizedTest
    @EnumSource(value = Motivo.class, names = {"NO_ENCONTRADO", "TRANSICION_INVALIDA"})
    void unaLiberacionSinArregloSeAbandonaUnaVez(Motivo motivo) {
        Orden orden = ordenNueva();
        inventario.falla = new ErrorOrdenes(motivo, "la reserva no se puede liberar");

        assertEquals(Optional.of(EstadoOrden.RECHAZADA), saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));
        assertTrue(ordenes.liberacionPendiente(orden.ordenId()), "la recuperación es quien la abandona y la registra");
        ordenes.envejecer(orden.ordenId(), AHORA.minusSeconds(120));

        List<Orden> pendientes = saga.conLiberacionPendiente(Duration.ofSeconds(30), 10);
        assertEquals(ResultadoLiberacion.ABANDONADA, saga.reintentarLiberacion(pendientes.getFirst()));

        assertFalse(ordenes.liberacionPendiente(orden.ordenId()));
        assertEquals(List.of(), saga.conLiberacionPendiente(Duration.ofSeconds(30), 10), "no vuelve a aparecer");
        assertEquals(EstadoOrden.RECHAZADA, estado(orden));
    }

    /** siOtroProcesoYaCerroLaLiberacionNoSePideRegistrarElAbandono verifica que solo abandona quien apaga la bandera */
    @Test
    void siOtroProcesoYaCerroLaLiberacionNoSePideRegistrarElAbandono() {
        Orden orden = ordenNueva();
        inventario.falla = new IllegalStateException("Inventario no responde");
        assertThrows(IllegalStateException.class, () -> saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));
        Orden leida = ordenes.buscar(orden.ordenId()).orElseThrow();
        inventario.falla = new ErrorOrdenes(Motivo.NO_ENCONTRADO, "la reserva no existe");
        assertTrue(ordenes.terminarLiberacion(orden.ordenId(), AHORA), "otro proceso apagó la bandera antes");

        ResultadoLiberacion resultado = saga.reintentarLiberacion(leida);

        assertNotEquals(ResultadoLiberacion.ABANDONADA, resultado);
        assertEquals(ResultadoLiberacion.YA_CERRADA, resultado);
        assertFalse(ordenes.liberacionPendiente(orden.ordenId()));
    }

    /** unErrorDeOtraClaseNoAbandonaLaLiberacion verifica que solo se abandonan los dos motivos sin arreglo */
    @Test
    void unErrorDeOtraClaseNoAbandonaLaLiberacion() {
        Orden orden = ordenNueva();
        inventario.falla = new IllegalStateException("Inventario no responde");
        assertThrows(IllegalStateException.class, () -> saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));
        inventario.falla = new ErrorOrdenes(Motivo.ARGUMENTO_INVALIDO, "reserva mal formada");

        assertThrows(ErrorOrdenes.class, () -> saga.reintentarLiberacion(ordenes.buscar(orden.ordenId()).orElseThrow()));

        assertTrue(ordenes.liberacionPendiente(orden.ordenId()));
    }

    @Test
    void unRechazoConLaOrdenExpiradaNoCambiaNada() {
        Orden orden = ordenNueva();
        saga.alExpirarReserva(orden.reservaId());

        assertEquals(Optional.of(EstadoOrden.EXPIRADA), saga.alRechazarPago(orden.ordenId(), "FONDOS_INSUFICIENTES"));

        assertEquals(List.of(), inventario.liberadas);
    }

    @Test
    void laReservaVencidaSoloExpiraUnaOrdenQueEsperaElPago() {
        Orden pendiente = ordenNueva();
        Orden completada = ordenNueva();
        saga.alAprobarPago(completada.ordenId());

        assertEquals(Optional.of(EstadoOrden.EXPIRADA), saga.alExpirarReserva(pendiente.reservaId()));
        assertEquals(Optional.of(EstadoOrden.COMPLETADA), saga.alExpirarReserva(completada.reservaId()));
        assertEquals(Optional.empty(), saga.alExpirarReserva(UUID.randomUUID()), "una reserva sin orden se ignora");
        assertEquals(Optional.empty(), saga.alAprobarPago(UUID.randomUUID()));
    }

    /** enCadaPasoIntermedio guarda una orden en cada paso intermedio, todas sin cambios desde hace dos minutos */
    private Map<EstadoOrden, Orden> enCadaPasoIntermedio() {
        Map<EstadoOrden, Orden> porEstado = new EnumMap<>(EstadoOrden.class);
        Orden aprobada = ordenNueva().pasarA(EstadoOrden.PAGO_APROBADO);
        Orden confirmando = ordenNueva().pasarA(EstadoOrden.PAGO_APROBADO).pasarA(EstadoOrden.CONFIRMANDO_ASIENTO);
        Orden boleto = ordenNueva().pasarA(EstadoOrden.PAGO_APROBADO).pasarA(EstadoOrden.CONFIRMANDO_ASIENTO)
                .pasarA(EstadoOrden.PENDIENTE_BOLETO);
        Orden compensando = ordenNueva().pasarA(EstadoOrden.PAGO_APROBADO).pasarA(EstadoOrden.CONFIRMANDO_ASIENTO)
                .pasarA(EstadoOrden.COMPENSANDO);
        for (Orden orden : List.of(aprobada, confirmando, boleto, compensando)) {
            ordenes.forzar(orden, AHORA.minusSeconds(120));
            porEstado.put(orden.estado(), orden);
        }
        return porEstado;
    }

    /** estadosDeLasDetenidas devuelve los estados de las órdenes que la recuperación puede retomar ahora */
    private Set<EstadoOrden> estadosDeLasDetenidas() {
        return saga.detenidas(Duration.ofSeconds(30), 10).stream().map(Orden::estado)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(EstadoOrden.class)));
    }

    @Test
    void conPagosEInventarioDisponiblesLaRecuperacionRetomaTodosLosPasosIntermedios() {
        enCadaPasoIntermedio();

        assertEquals(EstadoOrden.intermedios(), estadosDeLasDetenidas());
    }

    @Test
    void sinPagosLaRecuperacionNoRetomaLasCompensaciones() {
        enCadaPasoIntermedio();
        pagos.disponible = false;

        assertEquals(EnumSet.of(EstadoOrden.PAGO_APROBADO, EstadoOrden.CONFIRMANDO_ASIENTO,
                EstadoOrden.PENDIENTE_BOLETO), estadosDeLasDetenidas());
    }

    @Test
    void sinInventarioLaRecuperacionSoloRetomaLosBoletos() {
        enCadaPasoIntermedio();
        inventario.disponible = false;

        assertEquals(EnumSet.of(EstadoOrden.PENDIENTE_BOLETO), estadosDeLasDetenidas());
    }

    @Test
    void sinPagosNiInventarioLaRecuperacionSoloRetomaLosBoletos() {
        enCadaPasoIntermedio();
        pagos.disponible = false;
        inventario.disponible = false;

        assertEquals(EnumSet.of(EstadoOrden.PENDIENTE_BOLETO), estadosDeLasDetenidas());
    }

    @Test
    void sinInventarioLosBoletosOcupanElLoteAunqueHayaOrdenesMasAntiguasEnOtroPaso() {
        Orden vieja = ordenNueva().pasarA(EstadoOrden.PAGO_APROBADO);
        ordenes.forzar(vieja, AHORA.minusSeconds(900));
        Orden boleto = ordenNueva().pasarA(EstadoOrden.PAGO_APROBADO).pasarA(EstadoOrden.CONFIRMANDO_ASIENTO)
                .pasarA(EstadoOrden.PENDIENTE_BOLETO);
        ordenes.forzar(boleto, AHORA.minusSeconds(120));
        inventario.disponible = false;

        assertEquals(List.of(boleto), saga.detenidas(Duration.ofSeconds(30), 1));
    }

    @Test
    void laDisponibilidadDeLaSagaEsLaDeLosPuertos() {
        assertTrue(saga.pagosDisponibles());
        assertTrue(saga.inventarioDisponible());

        pagos.disponible = false;
        inventario.disponible = false;

        assertFalse(saga.pagosDisponibles());
        assertFalse(saga.inventarioDisponible());
    }

    @Test
    void laRecuperacionRetomaUnaOrdenQueSeDetuvoEnMedio() {
        Orden orden = ordenNueva();
        Orden detenida = orden.pasarA(EstadoOrden.PAGO_APROBADO).pasarA(EstadoOrden.CONFIRMANDO_ASIENTO);
        ordenes.forzar(detenida, AHORA.minusSeconds(120));
        Orden reciente = ordenNueva().pasarA(EstadoOrden.PAGO_APROBADO);
        ordenes.forzar(reciente, AHORA.minusSeconds(5));

        assertEquals(List.of(detenida), saga.detenidas(Duration.ofSeconds(30), 10),
                "una orden que cambió hace poco puede estar en manos de un consumidor");

        assertEquals(Optional.of(EstadoOrden.COMPLETADA), saga.avanzar(detenida.ordenId()));
        assertEquals(List.of(orden.reservaId()), inventario.confirmadas);
    }

    @Test
    void siFallaLaEmisionLaOrdenEsperaEnPendienteBoletoYLaRecuperacionLaTermina() {
        Orden orden = ordenNueva();
        notificaciones.fallar = true;

        assertThrows(IllegalStateException.class, () -> saga.alAprobarPago(orden.ordenId()));
        assertEquals(EstadoOrden.PENDIENTE_BOLETO, estado(orden));

        notificaciones.fallar = false;
        assertEquals(Optional.of(EstadoOrden.COMPLETADA), saga.avanzar(orden.ordenId()));
        assertEquals(1, inventario.confirmadas.size(), "el asiento no se vuelve a confirmar");
    }

    @Test
    void siFallaLaReversionLaOrdenSigueCompensandoHastaQueSeRepita() {
        Orden orden = ordenNueva();
        saga.alExpirarReserva(orden.reservaId());
        pagos.fallar = true;

        assertThrows(IllegalStateException.class, () -> saga.alAprobarPago(orden.ordenId()));
        assertEquals(EstadoOrden.COMPENSANDO, estado(orden));

        pagos.fallar = false;
        assertEquals(Optional.of(EstadoOrden.COMPENSADA), saga.avanzar(orden.ordenId()));
    }

    /** sinRespuestaAlConfirmarLaOrdenQuedaEnConfirmandoYElEventoSeDaPorAtendido verifica que no sube la excepción */
    @Test
    void sinRespuestaAlConfirmarLaOrdenQuedaEnConfirmandoYElEventoSeDaPorAtendido() {
        Orden orden = ordenNueva();
        inventario.falla = new ResultadoSinConfirmar("Inventario no respondió", null);

        assertEquals(Optional.of(EstadoOrden.CONFIRMANDO_ASIENTO), saga.alAprobarPago(orden.ordenId()));

        assertEquals(EstadoOrden.CONFIRMANDO_ASIENTO, estado(orden));
        assertEquals(List.of(
                "PENDIENTE_PAGO->PAGO_APROBADO PAGO_APROBADO",
                "PAGO_APROBADO->CONFIRMANDO_ASIENTO CONFIRMAR_ASIENTO"), ordenes.historial(orden.ordenId()));
        assertEquals(List.of(), notificaciones.emitidas);
    }

    /** laRecuperacionTerminaLaOrdenCuandoInventarioVuelve verifica que avanzar retoma el paso guardado */
    @Test
    void laRecuperacionTerminaLaOrdenCuandoInventarioVuelve() {
        Orden orden = ordenNueva();
        inventario.falla = new ResultadoSinConfirmar("Inventario no respondió", null);
        saga.alAprobarPago(orden.ordenId());
        inventario.falla = null;

        assertEquals(Optional.of(EstadoOrden.COMPLETADA), saga.avanzar(orden.ordenId()));

        assertEquals(List.of(orden.reservaId()), inventario.confirmadas, "solo la llamada que terminó el paso");
        assertEquals(List.of(orden.ordenId()), notificaciones.emitidas);
    }

    /** laRecuperacionSigueSinSilenciarLaFalla verifica que avanzar sí deja subir la falta de respuesta */
    @Test
    void laRecuperacionSigueSinSilenciarLaFalla() {
        Orden orden = ordenNueva();
        inventario.falla = new ResultadoSinConfirmar("Inventario no respondió", null);
        saga.alAprobarPago(orden.ordenId());

        assertThrows(ResultadoSinConfirmar.class, () -> saga.avanzar(orden.ordenId()));
        assertEquals(EstadoOrden.CONFIRMANDO_ASIENTO, estado(orden));
    }

    /** unaFallaDistintaSigueHaciendoReleerElEvento verifica que solo la falta de respuesta se da por atendida */
    @Test
    void unaFallaDistintaSigueHaciendoReleerElEvento() {
        Orden orden = ordenNueva();
        inventario.falla = new IllegalStateException("Inventario devolvió algo inesperado");

        assertThrows(IllegalStateException.class, () -> saga.alAprobarPago(orden.ordenId()));

        assertEquals(EstadoOrden.CONFIRMANDO_ASIENTO, estado(orden));
    }

    /** sinRespuestaAlRevertirElPagoLaOrdenSigueCompensando verifica la compensación de un pago tardío */
    @Test
    void sinRespuestaAlRevertirElPagoLaOrdenSigueCompensando() {
        Orden orden = ordenNueva();
        saga.alExpirarReserva(orden.reservaId());
        pagos.falla = new ResultadoSinConfirmar("Pagos no respondió", null);

        assertEquals(Optional.of(EstadoOrden.COMPENSANDO), saga.alAprobarPago(orden.ordenId()));

        pagos.falla = null;
        assertEquals(Optional.of(EstadoOrden.COMPENSADA), saga.avanzar(orden.ordenId()));
    }

    /** sinRespuestaAlLiberarElRechazoSeDaPorAtendidoYLaLiberacionQuedaPendiente verifica el rechazo sin Inventario */
    @Test
    void sinRespuestaAlLiberarElRechazoSeDaPorAtendidoYLaLiberacionQuedaPendiente() {
        Orden orden = ordenNueva();
        inventario.falla = new ResultadoSinConfirmar("Inventario no respondió", null);

        assertEquals(Optional.of(EstadoOrden.RECHAZADA), saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));

        assertTrue(ordenes.liberacionPendiente(orden.ordenId()));
        assertEquals(1, ordenes.historial(orden.ordenId()).size());
    }

    /** unaFallaAlLiberarDistintaDeSinRespuestaSigueSubiendo verifica que el rechazo no silencia otras fallas */
    @Test
    void unaFallaAlLiberarDistintaDeSinRespuestaSigueSubiendo() {
        Orden orden = ordenNueva();
        inventario.falla = new IllegalStateException("Inventario devolvió algo inesperado");

        assertThrows(IllegalStateException.class, () -> saga.alRechazarPago(orden.ordenId(), "TARJETA_RECHAZADA"));

        assertEquals(EstadoOrden.RECHAZADA, estado(orden));
        assertTrue(ordenes.liberacionPendiente(orden.ordenId()));
    }

    /**
     * InventarioDeLaSaga anota lo que se le pide; confirmar responde lo que diga la prueba, y confirmar y liberar
     * pueden fallar antes de aplicarse (falla); liberar también puede fallar después de aplicarse (perderRespuesta)
     */
    private static final class InventarioDeLaSaga implements ReservasDeInventario {
        private final List<UUID> confirmadas = new ArrayList<>();
        private final List<UUID> liberadas = new ArrayList<>();
        private Confirmacion respuesta = Confirmacion.CONFIRMADA;
        private RuntimeException falla;
        private boolean perderRespuesta;
        private boolean disponible = true;

        @Override
        public boolean disponible() {
            return disponible;
        }

        @Override
        public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
            throw new UnsupportedOperationException("la Saga no valida reservas");
        }

        @Override
        public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
            if (falla != null) {
                throw falla;
            }
            confirmadas.add(reservaId);
            return respuesta;
        }

        @Override
        public void liberar(UUID reservaId) {
            if (falla != null) {
                throw falla;
            }
            liberadas.add(reservaId);
            if (perderRespuesta) {
                perderRespuesta = false;
                throw new IllegalStateException("Inventario liberó pero la respuesta se perdió");
            }
        }
    }

    private static final class PagosDeLaSaga implements CobrosDePagos {
        private final List<UUID> cobradas = new ArrayList<>();
        private final List<UUID> revertidas = new ArrayList<>();
        private boolean fallar;
        private RuntimeException falla;
        private boolean disponible = true;

        @Override
        public boolean disponible() {
            return disponible;
        }

        @Override
        public void cobrar(Orden orden) {
            cobradas.add(orden.ordenId());
        }

        @Override
        public void revertir(UUID ordenId) {
            if (falla != null) {
                throw falla;
            }
            if (fallar) {
                throw new IllegalStateException("Pagos no responde");
            }
            revertidas.add(ordenId);
        }
    }

    private static final class NotificacionesDeLaSaga implements BoletosDeNotificaciones {
        private final List<UUID> emitidas = new ArrayList<>();
        private boolean fallar;

        @Override
        public String emitir(Orden orden) {
            if (fallar) {
                throw new IllegalStateException("Notificaciones no responde");
            }
            emitidas.add(orden.ordenId());
            return "boleto-" + orden.ordenId();
        }

        @Override
        public Optional<String> codigoQr(UUID ordenId) {
            return Optional.empty();
        }
    }
}
