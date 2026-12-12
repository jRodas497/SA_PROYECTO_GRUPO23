package ticketera.pagos.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.pagos.aplicacion.CobrarOrden.SolicitudDeCobro;
import ticketera.pagos.aplicacion.RevertirPago.Resultado;
import ticketera.pagos.dominio.EstadoPago;
import ticketera.pagos.dominio.ModoDeCobro;

class RevertirPagoTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00Z");

    private final PagosEnMemoria pagos = new PagosEnMemoria();
    private final PagosEnMemoria.Reloj reloj = new PagosEnMemoria.Reloj(AHORA);
    private final RevertirPago revertir = new RevertirPago(pagos, pagos, reloj);

    private UUID cobrada(ModoDeCobro modo) {
        UUID orden = UUID.randomUUID();
        new CobrarOrden(pagos, pagos, pagos, modo, Duration.ofSeconds(630), reloj)
                .ejecutar(new SolicitudDeCobro(orden, UUID.randomUUID(), 45_000, "GTQ"));
        return orden;
    }

    @Test
    void revierteUnPagoAprobadoYRepetirloNoCambiaNada() {
        UUID orden = cobrada(ModoDeCobro.APROBAR);

        assertEquals(Resultado.REVERTIDO, revertir.ejecutar(orden));
        assertEquals(Resultado.REVERTIDO, revertir.ejecutar(orden));

        assertEquals(EstadoPago.REVERTIDO, pagos.buscarPorOrden(orden).orElseThrow().estado());
        assertEquals(1, pagos.eventos().size());
    }

    @Test
    void unPagoRechazadoOInexistenteNoSeRevierte() {
        UUID rechazada = cobrada(ModoDeCobro.RECHAZAR);

        assertEquals(Resultado.SIN_PAGO_APROBADO, revertir.ejecutar(rechazada));
        assertEquals(Resultado.SIN_PAGO_APROBADO, revertir.ejecutar(UUID.randomUUID()));
        assertEquals(EstadoPago.RECHAZADO, pagos.buscarPorOrden(rechazada).orElseThrow().estado());
    }
}
