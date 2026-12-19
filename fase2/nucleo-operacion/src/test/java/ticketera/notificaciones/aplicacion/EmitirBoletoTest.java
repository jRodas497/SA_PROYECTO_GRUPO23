package ticketera.notificaciones.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import ticketera.notificaciones.aplicacion.EmitirBoleto.CompraConfirmada;
import ticketera.notificaciones.aplicacion.puertos.RepositorioBoletos;
import ticketera.notificaciones.aplicacion.puertos.Transacciones;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.notificaciones.dominio.BoletoEmitido;
import ticketera.notificaciones.dominio.ErrorNotificaciones;

/** Reglas de emisión con dobles en memoria; la unicidad real se prueba contra PostgreSQL en el monolito */
class EmitirBoletoTest {

    private final BoletosEnMemoria boletos = new BoletosEnMemoria();
    private final List<BoletoEmitido> publicados = new ArrayList<>();
    private final EmitirBoleto emitir = new EmitirBoleto(boletos, publicados::add, contenido -> "<svg/>",
            new Transacciones() {
                @Override
                public <T> T ejecutar(Supplier<T> trabajo) {
                    return trabajo.get();
                }
            }, Clock.systemUTC());

    @Test
    void emiteElBoletoYRegistraUnSoloEvento() {
        var resultado = emitir.ejecutar(compra("A-1"));

        assertTrue(resultado.nuevo());
        assertTrue(resultado.boleto().codigoQr().startsWith("TKT1." + resultado.boleto().boletoId() + "."));
        assertEquals(1, publicados.size());
        assertEquals(resultado.boleto().boletoId(), publicados.getFirst().boletoId());
    }

    @Test
    void repetirLaMismaCompraDevuelveElMismoBoletoSinPublicarOtraVez() {
        CompraConfirmada compra = compra("A-1");

        var primero = emitir.ejecutar(compra);
        var segundo = emitir.ejecutar(compra);

        assertFalse(segundo.nuevo());
        assertEquals(primero.boleto(), segundo.boleto());
        assertEquals(1, publicados.size());
    }

    @Test
    void otraOrdenNoPuedeRecibirElBoletoDelMismoAsiento() {
        emitir.ejecutar(compra("A-1"));

        var error = assertThrows(ErrorNotificaciones.class, () -> emitir.ejecutar(compra("A-1")));

        assertEquals(ErrorNotificaciones.Motivo.ASIENTO_YA_EMITIDO, error.motivo());
        assertEquals(1, publicados.size());
    }

    @Test
    void laMismaOrdenConOtrosDatosSeRechaza() {
        CompraConfirmada original = compra("A-1");
        emitir.ejecutar(original);
        var alterada = new CompraConfirmada(original.ordenId(), original.reservaId(), original.eventoId(), "A-2",
                original.compradorId());

        var error = assertThrows(ErrorNotificaciones.class, () -> emitir.ejecutar(alterada));

        assertEquals(ErrorNotificaciones.Motivo.ORDEN_CON_OTROS_DATOS, error.motivo());
    }

    @Test
    void cadaBoletoTieneUnCodigoDistintoQueNoApareceAlImprimirlo() {
        Boleto uno = emitir.ejecutar(compra("A-1")).boleto();
        Boleto otro = emitir.ejecutar(compra("A-2")).boleto();

        assertNotEquals(uno.codigoQr(), otro.codigoQr());
        assertFalse(uno.toString().contains(uno.codigoQr()));
    }

    @Test
    void faltarUnDatoNoEmiteNada() {
        var sinComprador = new CompraConfirmada(UUID.randomUUID(), UUID.randomUUID(), "evento", "A-1", " ");

        assertThrows(ErrorNotificaciones.class, () -> emitir.ejecutar(sinComprador));
        assertTrue(publicados.isEmpty());
    }

    private static CompraConfirmada compra(String asiento) {
        return new CompraConfirmada(UUID.randomUUID(), UUID.randomUUID(), "evento-1", asiento, "comprador-1");
    }

    private static final class BoletosEnMemoria implements RepositorioBoletos {
        private final Map<UUID, Boleto> porOrden = new LinkedHashMap<>();

        @Override
        public boolean insertarSiNoExiste(Boleto nuevo, String imagenQr) {
            boolean ocupado = porOrden.values().stream().anyMatch(b -> b.ordenId().equals(nuevo.ordenId())
                    || b.reservaId().equals(nuevo.reservaId())
                    || (b.eventoId().equals(nuevo.eventoId()) && b.asientoId().equals(nuevo.asientoId())));
            if (!ocupado) {
                porOrden.put(nuevo.ordenId(), nuevo);
            }
            return !ocupado;
        }

        @Override
        public Optional<Boleto> buscarPorOrden(UUID ordenId) {
            return Optional.ofNullable(porOrden.get(ordenId));
        }

        @Override
        public Optional<String> imagenQrDeOrden(UUID ordenId) {
            return buscarPorOrden(ordenId).map(b -> "<svg/>");
        }
    }
}
