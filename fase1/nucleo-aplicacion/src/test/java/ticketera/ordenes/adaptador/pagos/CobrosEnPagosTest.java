package ticketera.ordenes.adaptador.pagos;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.Orden;
import ticketera.pagos.aplicacion.CobrarOrden;
import ticketera.pagos.aplicacion.RevertirPago;
import ticketera.pagos.aplicacion.puertos.PublicadorEventos;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.pagos.dominio.EstadoPago;
import ticketera.pagos.dominio.EventoPagos;
import ticketera.pagos.dominio.ModoDeCobro;
import ticketera.pagos.dominio.Pago;
import ticketera.pagos.dominio.PagoAprobado;

class CobrosEnPagosTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00Z");
    private static final Clock RELOJ = Clock.fixed(AHORA, ZoneOffset.UTC);

    private final Pagos pagos = new Pagos();
    private final CobrosEnPagos cobros = new CobrosEnPagos(
            new CobrarOrden(pagos, pagos, pagos, ModoDeCobro.APROBAR, Duration.ofMinutes(10), RELOJ),
            new RevertirPago(pagos, pagos, RELOJ));

    private final Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1",
            "evento-1", "A-1-1", new Dinero("GTQ", 80_000), AHORA.plusSeconds(540), AHORA);

    @Test
    void cobrarPideElTotalDeLaOrdenUnaSolaVez() {
        cobros.cobrar(orden);
        cobros.cobrar(orden);

        Pago pago = pagos.buscarPorOrden(orden.ordenId()).orElseThrow();
        assertEquals(EstadoPago.APROBADO, pago.estado());
        assertEquals(80_000, pago.montoCentavos());
        assertEquals("GTQ", pago.moneda());
        assertEquals(orden.reservaId(), pago.reservaId());
        assertEquals(1, pagos.eventos.size(), "repetir el cobro no publica otro PagoAprobado");
        assertEquals(orden.ordenId(), ((PagoAprobado) pagos.eventos.get(0)).ordenId());
    }

    @Test
    void revertirDejaElPagoRevertidoYSePuedeRepetir() {
        cobros.cobrar(orden);

        cobros.revertir(orden.ordenId());
        cobros.revertir(orden.ordenId());

        assertEquals(EstadoPago.REVERTIDO, pagos.buscarPorOrden(orden.ordenId()).orElseThrow().estado());
    }

    @Test
    void revertirSinPagoNoFalla() {
        cobros.revertir(UUID.randomUUID());
    }

    /** Pagos guarda los pagos en un mapa y los eventos en una lista; la transacción solo ejecuta el trabajo */
    private static final class Pagos implements RepositorioPagos, PublicadorEventos, Transacciones {
        private final Map<UUID, Pago> porOrden = new HashMap<>();
        private final List<EventoPagos> eventos = new ArrayList<>();

        @Override
        public boolean insertarSiNoExiste(Pago pago) {
            return porOrden.putIfAbsent(pago.ordenId(), pago) == null;
        }

        @Override
        public Optional<Pago> buscarPorOrden(UUID ordenId) {
            return Optional.ofNullable(porOrden.get(ordenId));
        }

        @Override
        public List<Pago> pendientesPorAprobar(Instant ahora, int limite) {
            return List.of();
        }

        @Override
        public boolean aprobarSiPendiente(UUID pagoId, Instant ahora) {
            return false;
        }

        @Override
        public boolean revertirSiAprobado(UUID ordenId, Instant ahora) {
            Pago p = porOrden.get(ordenId);
            if (p == null || p.estado() != EstadoPago.APROBADO) {
                return false;
            }
            porOrden.put(ordenId, new Pago(p.pagoId(), p.ordenId(), p.reservaId(), p.montoCentavos(), p.moneda(),
                    EstadoPago.REVERTIDO, null, p.aprobarEn(), p.creadoEn()));
            return true;
        }

        @Override
        public void registrar(EventoPagos evento) {
            eventos.add(evento);
        }

        @Override
        public <T> T ejecutar(Supplier<T> trabajo) {
            return trabajo.get();
        }
    }
}
