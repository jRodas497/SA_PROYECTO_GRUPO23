package ticketera.pagos.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.pagos.aplicacion.CobrarOrden.SolicitudDeCobro;
import ticketera.pagos.dominio.EstadoPago;
import ticketera.pagos.dominio.ModoDeCobro;
import ticketera.pagos.dominio.PagoAprobado;

class AprobarPagosTardiosTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00Z");
    private static final Duration RETRASO = Duration.ofSeconds(630);

    private final PagosEnMemoria pagos = new PagosEnMemoria();
    private final PagosEnMemoria.Reloj reloj = new PagosEnMemoria.Reloj(AHORA);
    private final CobrarOrden cobrarTarde = new CobrarOrden(pagos, pagos, pagos, ModoDeCobro.APROBAR_TARDE, RETRASO,
            reloj);
    private final AprobarPagosTardios aprobar = new AprobarPagosTardios(pagos, pagos, pagos, reloj);

    @Test
    void antesDelRetrasoNoApruebaNada() {
        cobrarTarde.ejecutar(new SolicitudDeCobro(UUID.randomUUID(), UUID.randomUUID(), 45_000, "GTQ"));
        reloj.avanzar(RETRASO.minusSeconds(1));

        assertEquals(0, aprobar.ejecutar());
        assertTrue(pagos.eventos().isEmpty());
    }

    @Test
    void cumplidoElRetrasoApruebaCadaPagoUnaSolaVezConSuEvento() {
        UUID orden = UUID.randomUUID();
        cobrarTarde.ejecutar(new SolicitudDeCobro(orden, UUID.randomUUID(), 45_000, "GTQ"));
        reloj.avanzar(Duration.ofSeconds(5));
        cobrarTarde.ejecutar(new SolicitudDeCobro(UUID.randomUUID(), UUID.randomUUID(), 30_000, "GTQ"));
        reloj.avanzar(RETRASO);

        assertEquals(2, aprobar.ejecutar());
        assertEquals(0, aprobar.ejecutar());

        assertEquals(EstadoPago.APROBADO, pagos.buscarPorOrden(orden).orElseThrow().estado());
        assertEquals(2, pagos.eventos().size());
        PagoAprobado primero = assertInstanceOf(PagoAprobado.class, pagos.eventos().getFirst());
        assertEquals(orden, primero.ordenId());
        assertEquals(reloj.instant(), primero.ocurridoEn());
    }
}
