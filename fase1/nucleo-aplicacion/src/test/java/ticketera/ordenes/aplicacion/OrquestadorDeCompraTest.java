package ticketera.ordenes.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.dominio.Dinero;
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

    /** InventarioDeLaSaga anota lo que se le pide; confirmar responde lo que diga la prueba */
    private static final class InventarioDeLaSaga implements ReservasDeInventario {
        private final List<UUID> confirmadas = new ArrayList<>();
        private final List<UUID> liberadas = new ArrayList<>();
        private Confirmacion respuesta = Confirmacion.CONFIRMADA;

        @Override
        public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
            throw new UnsupportedOperationException("la Saga no valida reservas");
        }

        @Override
        public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
            confirmadas.add(reservaId);
            return respuesta;
        }

        @Override
        public void liberar(UUID reservaId) {
            liberadas.add(reservaId);
        }
    }

    private static final class PagosDeLaSaga implements CobrosDePagos {
        private final List<UUID> cobradas = new ArrayList<>();
        private final List<UUID> revertidas = new ArrayList<>();
        private boolean fallar;

        @Override
        public void cobrar(Orden orden) {
            cobradas.add(orden.ordenId());
        }

        @Override
        public void revertir(UUID ordenId) {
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
