package ticketera.pagos.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import ticketera.pagos.aplicacion.CobrarOrden.SolicitudDeCobro;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.pagos.dominio.ErrorPagos;
import ticketera.pagos.dominio.EstadoPago;
import ticketera.pagos.dominio.ModoDeCobro;
import ticketera.pagos.dominio.MotivoRechazo;
import ticketera.pagos.dominio.Pago;
import ticketera.pagos.dominio.PagoAprobado;
import ticketera.pagos.dominio.PagoRechazado;

class CobrarOrdenTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00Z");
    private static final Duration RETRASO = Duration.ofSeconds(630);

    private final PagosEnMemoria pagos = new PagosEnMemoria();
    private final PagosEnMemoria.Reloj reloj = new PagosEnMemoria.Reloj(AHORA);

    private CobrarOrden con(ModoDeCobro modo) {
        return new CobrarOrden(pagos, pagos, pagos, modo, RETRASO, reloj);
    }

    private static SolicitudDeCobro solicitud(UUID ordenId) {
        return new SolicitudDeCobro(ordenId, UUID.randomUUID(), 45_000, "GTQ");
    }

    @Test
    void conAprobarElPagoQuedaAprobadoYRegistraPagoAprobado() {
        UUID orden = UUID.randomUUID();

        Pago pago = con(ModoDeCobro.APROBAR).ejecutar(solicitud(orden));

        assertEquals(EstadoPago.APROBADO, pago.estado());
        assertEquals(1, pagos.eventos().size());
        PagoAprobado evento = assertInstanceOf(PagoAprobado.class, pagos.eventos().getFirst());
        assertEquals(orden, evento.ordenId());
        assertEquals(45_000, evento.montoCentavos());
    }

    @Test
    void conRechazarElPagoQuedaRechazadoYRegistraPagoRechazadoConSuMotivo() {
        Pago tarjeta = con(ModoDeCobro.RECHAZAR).ejecutar(solicitud(UUID.randomUUID()));
        Pago fondos = con(ModoDeCobro.RECHAZAR_FONDOS).ejecutar(solicitud(UUID.randomUUID()));

        assertEquals(EstadoPago.RECHAZADO, tarjeta.estado());
        assertEquals(MotivoRechazo.TARJETA_RECHAZADA,
                assertInstanceOf(PagoRechazado.class, pagos.eventos().get(0)).motivo());
        assertEquals(MotivoRechazo.FONDOS_INSUFICIENTES,
                assertInstanceOf(PagoRechazado.class, pagos.eventos().get(1)).motivo());
        assertEquals(MotivoRechazo.FONDOS_INSUFICIENTES, fondos.motivo());
    }

    @Test
    void conAprobarTardeElPagoQuedaPendienteSinEvento() {
        Pago pago = con(ModoDeCobro.APROBAR_TARDE).ejecutar(solicitud(UUID.randomUUID()));

        assertEquals(EstadoPago.PENDIENTE, pago.estado());
        assertEquals(AHORA.plus(RETRASO), pago.aprobarEn());
        assertTrue(pagos.eventos().isEmpty());
    }

    @Test
    void cobrarDosVecesLaMismaOrdenNoCobraDosVeces() {
        UUID orden = UUID.randomUUID();
        CobrarOrden cobrar = con(ModoDeCobro.APROBAR);

        Pago primero = cobrar.ejecutar(solicitud(orden));
        Pago segundo = cobrar.ejecutar(solicitud(orden));

        assertEquals(primero, segundo);
        assertEquals(1, pagos.eventos().size());
    }

    @Test
    void siOtroCobroGanaLaCarreraDevuelveEseSinOtroEvento() {
        UUID orden = UUID.randomUUID();
        Pago ganador = Pago.cobrar(UUID.randomUUID(), orden, UUID.randomUUID(), 45_000, "GTQ",
                ModoDeCobro.APROBAR, RETRASO, AHORA);
        Transacciones otraSolicitudGanaPrimero = new Transacciones() {
            @Override
            public <T> T ejecutar(Supplier<T> trabajo) {
                pagos.insertarSiNoExiste(ganador);
                return trabajo.get();
            }
        };
        CobrarOrden cobrar = new CobrarOrden(pagos, pagos, otraSolicitudGanaPrimero, ModoDeCobro.APROBAR, RETRASO,
                reloj);

        Pago pago = cobrar.ejecutar(solicitud(orden));

        assertEquals(ganador, pago);
        assertTrue(pagos.eventos().isEmpty());
    }

    @Test
    void exigeLaOrdenYUnMontoValido() {
        CobrarOrden cobrar = con(ModoDeCobro.APROBAR);

        assertThrows(ErrorPagos.class, () -> cobrar.ejecutar(new SolicitudDeCobro(null, UUID.randomUUID(), 1, "GTQ")));
        assertThrows(ErrorPagos.class,
                () -> cobrar.ejecutar(new SolicitudDeCobro(UUID.randomUUID(), UUID.randomUUID(), -5, "GTQ")));
        assertTrue(pagos.eventos().isEmpty());
    }
}
