package ticketera.pagos.dominio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.pagos.dominio.ErrorPagos.Motivo;

class PagoTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00Z");
    private static final UUID ORDEN = UUID.randomUUID();
    private static final UUID RESERVA = UUID.randomUUID();

    private static Pago cobrar(ModoDeCobro modo) {
        return Pago.cobrar(UUID.randomUUID(), ORDEN, RESERVA, 45_000, "GTQ", modo, Duration.ofMinutes(11), AHORA);
    }

    @Test
    void cadaModoDejaElPagoEnSuEstado() {
        Pago aprobado = cobrar(ModoDeCobro.APROBAR);
        assertEquals(EstadoPago.APROBADO, aprobado.estado());
        assertEquals(null, aprobado.motivo());

        Pago rechazado = cobrar(ModoDeCobro.RECHAZAR);
        assertEquals(EstadoPago.RECHAZADO, rechazado.estado());
        assertEquals(MotivoRechazo.TARJETA_RECHAZADA, rechazado.motivo());

        Pago sinFondos = cobrar(ModoDeCobro.RECHAZAR_FONDOS);
        assertEquals(EstadoPago.RECHAZADO, sinFondos.estado());
        assertEquals(MotivoRechazo.FONDOS_INSUFICIENTES, sinFondos.motivo());
    }

    @Test
    void elModoTardeDejaElPagoPendienteHastaElRetraso() {
        Pago tarde = cobrar(ModoDeCobro.APROBAR_TARDE);

        assertEquals(EstadoPago.PENDIENTE, tarde.estado());
        assertEquals(AHORA.plus(Duration.ofMinutes(11)), tarde.aprobarEn());
        assertFalse(tarde.listoParaAprobar(AHORA.plus(Duration.ofMinutes(10))));
        assertTrue(tarde.listoParaAprobar(AHORA.plus(Duration.ofMinutes(11))));
        assertFalse(cobrar(ModoDeCobro.APROBAR).listoParaAprobar(AHORA.plus(Duration.ofHours(1))));
    }

    @Test
    void soloUnPagoRechazadoTieneMotivo() {
        assertEquals(Motivo.TRANSICION_INVALIDA, assertThrows(ErrorPagos.class, () -> new Pago(UUID.randomUUID(),
                ORDEN, RESERVA, 45_000, "GTQ", EstadoPago.APROBADO, MotivoRechazo.TARJETA_RECHAZADA, null, AHORA))
                .motivo());
        assertEquals(Motivo.TRANSICION_INVALIDA, assertThrows(ErrorPagos.class, () -> new Pago(UUID.randomUUID(),
                ORDEN, RESERVA, 45_000, "GTQ", EstadoPago.RECHAZADO, null, null, AHORA)).motivo());
    }

    @Test
    void exigeLosDatosDelCobro() {
        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorPagos.class,
                () -> Pago.cobrar(UUID.randomUUID(), null, RESERVA, 45_000, "GTQ", ModoDeCobro.APROBAR,
                        Duration.ZERO, AHORA)).motivo());
        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorPagos.class,
                () -> Pago.cobrar(UUID.randomUUID(), ORDEN, RESERVA, -1, "GTQ", ModoDeCobro.APROBAR,
                        Duration.ZERO, AHORA)).motivo());
        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorPagos.class,
                () -> Pago.cobrar(UUID.randomUUID(), ORDEN, RESERVA, 45_000, " ", ModoDeCobro.APROBAR,
                        Duration.ZERO, AHORA)).motivo());
    }

    @Test
    void losEventosLlevanElResultadoDelCobro() {
        Pago aprobado = cobrar(ModoDeCobro.APROBAR);
        PagoAprobado evento = PagoAprobado.de(aprobado, AHORA);
        assertEquals(aprobado.pagoId(), evento.pagoId());
        assertEquals(ORDEN, evento.ordenId());
        assertEquals(RESERVA, evento.reservaId());
        assertEquals(45_000, evento.montoCentavos());
        assertEquals("GTQ", evento.moneda());
        assertEquals(AHORA, evento.ocurridoEn());

        Pago rechazado = cobrar(ModoDeCobro.RECHAZAR);
        PagoRechazado rechazo = PagoRechazado.de(rechazado, AHORA);
        assertEquals(MotivoRechazo.TARJETA_RECHAZADA, rechazo.motivo());
        assertEquals(ORDEN, rechazo.ordenId());
    }
}
