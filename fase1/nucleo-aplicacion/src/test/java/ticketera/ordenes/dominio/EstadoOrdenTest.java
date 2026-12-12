package ticketera.ordenes.dominio;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ticketera.ordenes.dominio.EstadoOrden.*;

import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;

class EstadoOrdenTest {

    @Test
    void laCompraFelizAvanzaPasoAPaso() {
        assertTrue(PENDIENTE_PAGO.puedePasarA(PAGO_APROBADO));
        assertTrue(PAGO_APROBADO.puedePasarA(CONFIRMANDO_ASIENTO));
        assertTrue(CONFIRMANDO_ASIENTO.puedePasarA(PENDIENTE_BOLETO));
        assertTrue(PENDIENTE_BOLETO.puedePasarA(COMPLETADA));
    }

    @Test
    void lasCompensacionesSalenDeLosPasosQueLasPermiten() {
        assertTrue(PENDIENTE_PAGO.puedePasarA(RECHAZADA));
        assertTrue(PENDIENTE_PAGO.puedePasarA(EXPIRADA));
        assertTrue(CONFIRMANDO_ASIENTO.puedePasarA(COMPENSANDO));
        assertTrue(EXPIRADA.puedePasarA(COMPENSANDO), "un pago que llega después de vencer la reserva se revierte");
        assertTrue(COMPENSANDO.puedePasarA(COMPENSADA));
    }

    @Test
    void ningunPasoSeSaltaNiRetrocede() {
        assertFalse(PENDIENTE_PAGO.puedePasarA(COMPLETADA), "no hay boleto sin confirmar el asiento");
        assertFalse(PAGO_APROBADO.puedePasarA(PENDIENTE_BOLETO));
        assertFalse(PENDIENTE_BOLETO.puedePasarA(COMPENSANDO), "un asiento vendido no se compensa");
        assertFalse(COMPENSANDO.puedePasarA(PENDIENTE_PAGO));
    }

    @Test
    void desdeUnEstadoFinalNoSeSaleSalvoLaExpiradaConPagoTardio() {
        for (EstadoOrden desde : Set.of(COMPLETADA, RECHAZADA, COMPENSADA)) {
            for (EstadoOrden hacia : EstadoOrden.values()) {
                assertFalse(desde.puedePasarA(hacia), desde + " -> " + hacia);
            }
        }
        assertEquals(EnumSet.of(COMPENSANDO), EnumSet.copyOf(EXPIRADA.siguientes()));
    }

    @Test
    void losPasosIntermediosSonLosQueRetomaLaRecuperacion() {
        assertEquals(EnumSet.of(PAGO_APROBADO, CONFIRMANDO_ASIENTO, PENDIENTE_BOLETO, COMPENSANDO),
                EnumSet.copyOf(EstadoOrden.intermedios()));
        assertTrue(COMPLETADA.esFinal());
        assertTrue(EXPIRADA.esFinal());
        assertFalse(PENDIENTE_PAGO.esFinal());
        assertFalse(COMPENSANDO.esFinal());
    }

    @Test
    void validarRechazaUnaTransicionNoPermitida() {
        assertDoesNotThrow(() -> PENDIENTE_PAGO.validarPasoA(PAGO_APROBADO));
        ErrorOrdenes error = assertThrows(ErrorOrdenes.class, () -> COMPLETADA.validarPasoA(COMPENSANDO));
        assertEquals(Motivo.TRANSICION_INVALIDA, error.motivo());
    }
}
