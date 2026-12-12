package ticketera.ordenes.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.Orden;

class ConsultarOrdenTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T20:00:00Z");

    private final OrdenesEnMemoria ordenes = new OrdenesEnMemoria();
    private final ConsultarOrden consultarOrden = new ConsultarOrden(ordenes);
    private final Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1",
            "evento-1", "A-1-1", new Dinero("GTQ", 45_000), AHORA.plusSeconds(540), AHORA);

    @Test
    void devuelveLaOrdenASuComprador() {
        ordenes.insertarSiNoExiste(orden);

        assertEquals(orden, consultarOrden.ejecutar(orden.ordenId(), "comprador-1"));
    }

    @Test
    void laOrdenDeOtroCompradorNoSeEncuentra() {
        ordenes.insertarSiNoExiste(orden);

        ErrorOrdenes error = assertThrows(ErrorOrdenes.class,
                () -> consultarOrden.ejecutar(orden.ordenId(), "comprador-2"));

        assertEquals(Motivo.NO_ENCONTRADO, error.motivo());
    }

    @Test
    void unaOrdenInexistenteNoSeEncuentra() {
        ErrorOrdenes error = assertThrows(ErrorOrdenes.class,
                () -> consultarOrden.ejecutar(UUID.randomUUID(), "comprador-1"));

        assertEquals(Motivo.NO_ENCONTRADO, error.motivo());
    }

    @Test
    void exigeOrdenYComprador() {
        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorOrdenes.class,
                () -> consultarOrden.ejecutar(null, "comprador-1")).motivo());
        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorOrdenes.class,
                () -> consultarOrden.ejecutar(orden.ordenId(), " ")).motivo());
    }
}
