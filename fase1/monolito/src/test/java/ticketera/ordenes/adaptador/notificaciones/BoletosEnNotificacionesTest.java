package ticketera.ordenes.adaptador.notificaciones;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import ticketera.notificaciones.aplicacion.ConsultarBoleto;
import ticketera.notificaciones.aplicacion.EmitirBoleto;
import ticketera.notificaciones.aplicacion.puertos.RepositorioBoletos;
import ticketera.notificaciones.aplicacion.puertos.Transacciones;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.Orden;

/** BoletosEnNotificacionesTest verifica el puente de la Saga hacia los casos de uso reales de Notificaciones */
class BoletosEnNotificacionesTest {

    /** AHORA es el instante fijo del reloj de EmitirBoleto */
    private static final Instant AHORA = Instant.parse("2026-12-11T21:00:00Z");

    private final Boletos boletos = new Boletos();
    private final BoletosEnNotificaciones puente = new BoletosEnNotificaciones(
            new EmitirBoleto(boletos, evento -> { }, contenido -> "<svg/>", boletos, Clock.fixed(AHORA, ZoneOffset.UTC)),
            new ConsultarBoleto(boletos));

    private final Orden orden = Orden.nueva(UUID.randomUUID(), UUID.randomUUID(), "comprador-1", "clave-1",
            "evento-1", "A-1-1", new Dinero("GTQ", 80_000), AHORA.plusSeconds(540), AHORA);

    /** emitirDevuelveElBoletoDeLaOrdenAunqueSeRepita verifica la idempotencia por orden */
    @Test
    void emitirDevuelveElBoletoDeLaOrdenAunqueSeRepita() {
        String primero = puente.emitir(orden);
        String repetido = puente.emitir(orden);

        assertEquals(primero, repetido);
        Boleto boleto = boletos.porOrden.get(orden.ordenId());
        assertEquals(primero, boleto.boletoId().toString());
        assertEquals(orden.reservaId(), boleto.reservaId());
        assertEquals("A-1-1", boleto.asientoId());
        assertEquals("comprador-1", boleto.compradorId());
    }

    /** codigoQrEsElDelBoletoEmitido verifica lo que ConsultarOrden devuelve al comprador */
    @Test
    void codigoQrEsElDelBoletoEmitido() {
        assertEquals(Optional.empty(), puente.codigoQr(orden.ordenId()));

        String boletoId = puente.emitir(orden);

        String qr = puente.codigoQr(orden.ordenId()).orElseThrow();
        assertTrue(qr.startsWith("TKT1." + boletoId + "."));
    }

    /** Boletos guarda un boleto por orden en memoria; la transacción solo ejecuta el trabajo */
    private static final class Boletos implements RepositorioBoletos, Transacciones {
        private final Map<UUID, Boleto> porOrden = new HashMap<>();

        @Override
        public boolean insertarSiNoExiste(Boleto boleto, String imagenQr) {
            return porOrden.putIfAbsent(boleto.ordenId(), boleto) == null;
        }

        @Override
        public Optional<Boleto> buscarPorOrden(UUID ordenId) {
            return Optional.ofNullable(porOrden.get(ordenId));
        }

        @Override
        public Optional<String> imagenQrDeOrden(UUID ordenId) {
            return Optional.empty();
        }

        @Override
        public <T> T ejecutar(Supplier<T> trabajo) {
            return trabajo.get();
        }
    }
}
