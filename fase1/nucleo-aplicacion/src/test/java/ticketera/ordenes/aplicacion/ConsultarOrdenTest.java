package ticketera.ordenes.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

class ConsultarOrdenTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T20:00:00Z");

    private final OrdenesEnMemoria ordenes = new OrdenesEnMemoria();
    private final List<UUID> qrPedidos = new ArrayList<>();
    private final ConsultarOrden consultarOrden = new ConsultarOrden(ordenes, new BoletosDeNotificaciones() {
        @Override
        public String emitir(Orden o) {
            throw new UnsupportedOperationException("consultar no emite boletos");
        }

        @Override
        public Optional<String> codigoQr(UUID ordenId) {
            qrPedidos.add(ordenId);
            return Optional.of("TKT1.qr-de-prueba");
        }
    });
    private final Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1",
            "evento-1", "A-1-1", new Dinero("GTQ", 45_000), AHORA.plusSeconds(540), AHORA);

    @Test
    void devuelveLaOrdenASuCompradorSinQrMientrasNoEsteCompletada() {
        ordenes.insertarSiNoExiste(orden);

        ConsultarOrden.Consulta consulta = consultarOrden.ejecutar(orden.ordenId(), "comprador-1");

        assertEquals(orden, consulta.orden());
        assertEquals(Optional.empty(), consulta.codigoQr());
        assertEquals(List.of(), qrPedidos, "sin boleto no hace falta preguntar a Notificaciones");
    }

    @Test
    void unaOrdenCompletadaTraeElCodigoQrDeSuBoleto() {
        Orden completada = orden.pasarA(EstadoOrden.PAGO_APROBADO).pasarA(EstadoOrden.CONFIRMANDO_ASIENTO)
                .pasarA(EstadoOrden.PENDIENTE_BOLETO).completar("boleto-1");
        ordenes.forzar(completada, AHORA);

        ConsultarOrden.Consulta consulta = consultarOrden.ejecutar(orden.ordenId(), "comprador-1");

        assertEquals("boleto-1", consulta.orden().boletoId());
        assertEquals(Optional.of("TKT1.qr-de-prueba"), consulta.codigoQr());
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
