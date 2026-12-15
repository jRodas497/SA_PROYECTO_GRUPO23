package ticketera.ordenes.dominio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;

class OrdenTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T20:00:00Z");
    private static final Instant VENCE = AHORA.plusSeconds(540);
    private static final Dinero PRECIO = new Dinero("GTQ", 45_000);

    private static Orden nueva(String compradorId) {
        return Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), compradorId, "clave-1", "evento-1", "A-1-1",
                PRECIO, VENCE, AHORA);
    }

    @Test
    void unaOrdenNuevaQuedaPendienteDePagoSinBoleto() {
        Orden orden = nueva("comprador-1");

        assertEquals(EstadoOrden.PENDIENTE_PAGO, orden.estado());
        assertEquals(PRECIO, orden.total());
        assertEquals(VENCE, orden.reservaExpiraEn());
        assertEquals(AHORA, orden.creadaEn());
        assertNull(orden.boletoId());
    }

    @Test
    void perteneceSoloASuComprador() {
        Orden orden = nueva("comprador-1");

        assertTrue(orden.perteneceA("comprador-1"));
        assertFalse(orden.perteneceA("comprador-2"));
    }

    @Test
    void exigeLosDatosDeLaCompra() {
        ErrorOrdenes sinComprador = assertThrows(ErrorOrdenes.class, () -> nueva(" "));
        assertEquals(Motivo.ARGUMENTO_INVALIDO, sinComprador.motivo());

        ErrorOrdenes sinClave = assertThrows(ErrorOrdenes.class, () -> Orden.nueva(UUID.randomUUID(),
                UUID.randomUUID(), "comprador-1", "", "evento-1", "A-1-1", PRECIO, VENCE, AHORA));
        assertEquals(Motivo.ARGUMENTO_INVALIDO, sinClave.motivo());

        ErrorOrdenes sinTotal = assertThrows(ErrorOrdenes.class, () -> Orden.nueva(UUID.randomUUID(),
                UUID.randomUUID(), "comprador-1", "clave-1", "evento-1", "A-1-1", null, VENCE, AHORA));
        assertEquals(Motivo.ARGUMENTO_INVALIDO, sinTotal.motivo());
    }

    @Test
    void soloUnaOrdenCompletadaTieneBoleto() {
        Orden pendiente = nueva("comprador-1");

        ErrorOrdenes pendienteConBoleto = assertThrows(ErrorOrdenes.class, () -> new Orden(pendiente.ordenId(),
                pendiente.reservaId(), pendiente.compradorId(), pendiente.claveIdempotencia(), pendiente.eventoId(),
                pendiente.asientoId(), PRECIO, EstadoOrden.PENDIENTE_PAGO, VENCE, AHORA, "boleto-1"));
        assertEquals(Motivo.TRANSICION_INVALIDA, pendienteConBoleto.motivo());

        ErrorOrdenes completadaSinBoleto = assertThrows(ErrorOrdenes.class, () -> new Orden(pendiente.ordenId(),
                pendiente.reservaId(), pendiente.compradorId(), pendiente.claveIdempotencia(), pendiente.eventoId(),
                pendiente.asientoId(), PRECIO, EstadoOrden.COMPLETADA, VENCE, AHORA, null));
        assertEquals(Motivo.TRANSICION_INVALIDA, completadaSinBoleto.motivo());
    }

    @Test
    void elDineroNoAceptaMontosNegativosNiMonedaVacia() {
        assertEquals(Motivo.ARGUMENTO_INVALIDO,
                assertThrows(ErrorOrdenes.class, () -> new Dinero("GTQ", -1)).motivo());
        assertEquals(Motivo.ARGUMENTO_INVALIDO,
                assertThrows(ErrorOrdenes.class, () -> new Dinero(" ", 100)).motivo());
    }

    @Test
    void ordenCreadaLlevaLaSolicitudDePagoCompleta() {
        Orden orden = nueva("comprador-1");

        OrdenCreada evento = OrdenCreada.de(orden);

        assertEquals(orden.ordenId(), evento.ordenId());
        assertEquals(orden.reservaId(), evento.reservaId());
        assertEquals("evento-1", evento.eventoId());
        assertEquals("A-1-1", evento.asientoId());
        assertEquals("comprador-1", evento.compradorId());
        assertEquals(PRECIO, evento.total());
        assertEquals(AHORA, evento.ocurridoEn());
    }

    @Test
    void pasarAValidaElPasoYConservaLosDatos() {
        Orden orden = nueva("comprador-1");

        Orden aprobada = orden.pasarA(EstadoOrden.PAGO_APROBADO);

        assertEquals(EstadoOrden.PAGO_APROBADO, aprobada.estado());
        assertEquals(orden.ordenId(), aprobada.ordenId());
        assertEquals(orden.total(), aprobada.total());
        ErrorOrdenes error = assertThrows(ErrorOrdenes.class, () -> orden.pasarA(EstadoOrden.COMPLETADA));
        assertEquals(Motivo.TRANSICION_INVALIDA, error.motivo());
    }

    @Test
    void completarSoloDesdePendienteBoletoYConBoleto() {
        Orden lista = nueva("comprador-1").pasarA(EstadoOrden.PAGO_APROBADO)
                .pasarA(EstadoOrden.CONFIRMANDO_ASIENTO).pasarA(EstadoOrden.PENDIENTE_BOLETO);

        Orden completada = lista.completar("boleto-1");

        assertEquals(EstadoOrden.COMPLETADA, completada.estado());
        assertEquals("boleto-1", completada.boletoId());
        assertThrows(ErrorOrdenes.class, () -> nueva("comprador-1").completar("boleto-1"));
        assertThrows(ErrorOrdenes.class, () -> lista.completar(" "));
    }
}
