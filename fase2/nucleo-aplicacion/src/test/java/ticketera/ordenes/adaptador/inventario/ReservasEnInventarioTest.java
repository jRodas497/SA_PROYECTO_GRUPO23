package ticketera.ordenes.adaptador.inventario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.ReservaVigente;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;

class ReservasEnInventarioTest {

    private static final UUID RESERVA = UUID.randomUUID();
    private static final Instant VENCE = Instant.parse("2026-12-11T20:09:00Z");

    /** GestionReservas que responde lo que la prueba indica, para probar solo la traducción del adaptador. */
    private static ReservasEnInventario con(Supplier<GestionReservas.ReservaVigente> respuesta) {
        return new ReservasEnInventario(new GestionReservas(null, null, null, null) {
            @Override
            public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
                return respuesta.get();
            }
        });
    }

    private static ErrorOrdenes fallaCon(ErrorInventario.Motivo motivo) {
        ReservasEnInventario reservas = con(() -> {
            throw new ErrorInventario(motivo, "detalle de inventario");
        });
        return assertThrows(ErrorOrdenes.class, () -> reservas.obtenerVigente(RESERVA, "comprador-1"));
    }

    @Test
    void entregaLaReservaVigenteDeInventario() {
        ReservasEnInventario reservas = con(
                () -> new GestionReservas.ReservaVigente(RESERVA, "evento-1", "A-1-1", "vip", VENCE));

        assertEquals(new ReservaVigente(RESERVA, "evento-1", "A-1-1", "vip", VENCE),
                reservas.obtenerVigente(RESERVA, "comprador-1"));
    }

    @Test
    void traduceLosErroresDeInventarioAlMismoMotivoDeOrdenes() {
        assertEquals(Motivo.NO_ENCONTRADO, fallaCon(ErrorInventario.Motivo.NO_ENCONTRADO).motivo());
        assertEquals(Motivo.RESERVA_NO_VIGENTE, fallaCon(ErrorInventario.Motivo.RESERVA_NO_VIGENTE).motivo());
        assertEquals(Motivo.ARGUMENTO_INVALIDO, fallaCon(ErrorInventario.Motivo.ARGUMENTO_INVALIDO).motivo());
        assertEquals(Motivo.TRANSICION_INVALIDA, fallaCon(ErrorInventario.Motivo.TRANSICION_INVALIDA).motivo());
        assertEquals("detalle de inventario", fallaCon(ErrorInventario.Motivo.NO_ENCONTRADO).getMessage());
    }
}
