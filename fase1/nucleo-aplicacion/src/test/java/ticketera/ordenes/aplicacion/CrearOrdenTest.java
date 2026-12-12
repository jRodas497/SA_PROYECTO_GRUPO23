package ticketera.ordenes.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.aplicacion.puertos.PreciosDeCatalogo;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.ReservaVigente;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;
import ticketera.ordenes.dominio.OrdenCreada;

class CrearOrdenTest {

    private static final Instant AHORA = Instant.parse("2026-12-11T20:00:00Z");
    private static final Dinero PRECIO_VIP = new Dinero("GTQ", 45_000);

    private final OrdenesEnMemoria ordenes = new OrdenesEnMemoria();
    private final InventarioDeMentira inventario = new InventarioDeMentira();
    private final Map<String, Dinero> precios = new HashMap<>(Map.of("evento-1/vip", PRECIO_VIP));
    private final PreciosDeCatalogo catalogo = (eventoId, zonaId) -> Optional.ofNullable(precios.get(eventoId + "/" + zonaId));
    private final CrearOrden crearOrden = new CrearOrden(inventario, catalogo, ordenes, ordenes, ordenes,
            Clock.fixed(AHORA, ZoneOffset.UTC));

    @Test
    void creaLaOrdenPendienteConElPrecioDeCatalogoYRegistraOrdenCreada() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");

        Orden orden = crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1"));

        assertEquals(EstadoOrden.PENDIENTE_PAGO, orden.estado());
        assertEquals(reservaId, orden.reservaId());
        assertEquals("evento-1", orden.eventoId());
        assertEquals(PRECIO_VIP, orden.total());
        assertEquals(inventario.vence, orden.reservaExpiraEn());
        assertEquals(1, ordenes.cantidad());
        assertEquals(1, ordenes.eventos().size());
        OrdenCreada evento = ordenes.eventos().getFirst();
        assertEquals(orden.ordenId(), evento.ordenId());
        assertEquals(PRECIO_VIP, evento.total());
    }

    @Test
    void repetirLaSolicitudDevuelveLaMismaOrdenSinOtroEvento() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");
        Orden primera = crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1"));

        Orden repetida = crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1"));
        Orden otraClave = crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-2", "comprador-1"));

        assertEquals(primera, repetida);
        assertEquals(primera, otraClave);
        assertEquals(1, ordenes.cantidad());
        assertEquals(1, ordenes.eventos().size());
    }

    @Test
    void elReintentoDevuelveLaOrdenAunqueLaReservaYaNoEsteVigente() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");
        Orden primera = crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1"));
        inventario.noVigente(reservaId);

        Orden repetida = crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1"));

        assertEquals(primera, repetida);
    }

    @Test
    void unaReservaVencidaNoCreaOrden() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");
        inventario.noVigente(reservaId);

        ErrorOrdenes error = assertThrows(ErrorOrdenes.class,
                () -> crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1")));

        assertEquals(Motivo.RESERVA_NO_VIGENTE, error.motivo());
        assertEquals(0, ordenes.cantidad());
        assertTrue(ordenes.eventos().isEmpty());
    }

    @Test
    void laReservaDeOtroCompradorNoSeEncuentra() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");

        ErrorOrdenes error = assertThrows(ErrorOrdenes.class,
                () -> crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-2")));

        assertEquals(Motivo.NO_ENCONTRADO, error.motivo());
        assertEquals(0, ordenes.cantidad());
    }

    @Test
    void laOrdenDeOtroCompradorNoSeRevela() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");
        crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1"));

        ErrorOrdenes error = assertThrows(ErrorOrdenes.class,
                () -> crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-2")));

        assertEquals(Motivo.NO_ENCONTRADO, error.motivo());
    }

    @Test
    void sinPrecioEnCatalogoNoCreaLaOrden() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "general");

        assertThrows(IllegalStateException.class,
                () -> crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1")));

        assertEquals(0, ordenes.cantidad());
        assertTrue(ordenes.eventos().isEmpty());
    }

    @Test
    void siOtraSolicitudGanaLaCarreraDevuelveSuOrdenSinOtroEvento() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");
        Orden ganadora = Orden.nueva(UUID.randomUUID(), reservaId, "comprador-1", "clave-1", "evento-1", "A-1-1",
                PRECIO_VIP, inventario.vence, AHORA);
        inventario.alConsultar = () -> ordenes.insertarSiNoExiste(ganadora);

        Orden orden = crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", "comprador-1"));

        assertEquals(ganadora, orden);
        assertEquals(1, ordenes.cantidad());
        assertTrue(ordenes.eventos().isEmpty());
    }

    @Test
    void exigeReservaClaveYComprador() {
        UUID reservaId = inventario.reservaVigente("comprador-1", "vip");

        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorOrdenes.class,
                () -> crearOrden.ejecutar(new CrearOrden.Solicitud(null, "clave-1", "comprador-1"))).motivo());
        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorOrdenes.class,
                () -> crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, " ", "comprador-1"))).motivo());
        assertEquals(Motivo.ARGUMENTO_INVALIDO, assertThrows(ErrorOrdenes.class,
                () -> crearOrden.ejecutar(new CrearOrden.Solicitud(reservaId, "clave-1", null))).motivo());
    }

    /** Puerto de Inventario de prueba: guarda reservas por id y responde como GestionReservas.obtenerVigente. */
    private static final class InventarioDeMentira implements ReservasDeInventario {

        private record Registro(String compradorId, String zonaId, boolean vigente) {
        }

        private final Map<UUID, Registro> reservas = new HashMap<>();
        private final Instant vence = AHORA.plusSeconds(540);
        private Runnable alConsultar = () -> { };

        UUID reservaVigente(String compradorId, String zonaId) {
            UUID reservaId = UUID.randomUUID();
            reservas.put(reservaId, new Registro(compradorId, zonaId, true));
            return reservaId;
        }

        void noVigente(UUID reservaId) {
            Registro r = reservas.get(reservaId);
            reservas.put(reservaId, new Registro(r.compradorId(), r.zonaId(), false));
        }

        @Override
        public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
            alConsultar.run();
            Registro r = reservas.get(reservaId);
            if (r == null || !r.compradorId().equals(compradorId)) {
                throw new ErrorOrdenes(Motivo.NO_ENCONTRADO, "no existe la reserva " + reservaId);
            }
            if (!r.vigente()) {
                throw new ErrorOrdenes(Motivo.RESERVA_NO_VIGENTE, "la reserva " + reservaId + " venció");
            }
            return new ReservaVigente(reservaId, "evento-1", "A-1-1", r.zonaId(), vence);
        }

        @Override
        public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
            throw new UnsupportedOperationException("CrearOrden no confirma reservas");
        }

        @Override
        public void liberar(UUID reservaId) {
            throw new UnsupportedOperationException("CrearOrden no libera reservas");
        }
    }
}
