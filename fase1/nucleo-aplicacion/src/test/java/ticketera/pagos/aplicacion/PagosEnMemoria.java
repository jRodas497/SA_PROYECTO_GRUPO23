package ticketera.pagos.aplicacion;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import ticketera.pagos.aplicacion.puertos.PublicadorEventos;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.pagos.dominio.EstadoPago;
import ticketera.pagos.dominio.EventoPagos;
import ticketera.pagos.dominio.Pago;

/**
 * Esquema pagos en memoria para probar los casos de uso: un pago por orden, como el UNIQUE de la tabla, y
 * transiciones condicionadas al estado, como los UPDATE del adaptador JDBC.
 */
final class PagosEnMemoria implements RepositorioPagos, PublicadorEventos, Transacciones {

    private final Map<UUID, Pago> porOrden = new LinkedHashMap<>();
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
        return porOrden.values().stream()
                .filter(p -> p.listoParaAprobar(ahora))
                .sorted(Comparator.comparing(Pago::aprobarEn))
                .limit(limite)
                .toList();
    }

    @Override
    public boolean aprobarSiPendiente(UUID pagoId, Instant ahora) {
        return cambiar(pagoId, EstadoPago.PENDIENTE, EstadoPago.APROBADO);
    }

    @Override
    public boolean revertirSiAprobado(UUID ordenId, Instant ahora) {
        Pago pago = porOrden.get(ordenId);
        return pago != null && cambiar(pago.pagoId(), EstadoPago.APROBADO, EstadoPago.REVERTIDO);
    }

    private boolean cambiar(UUID pagoId, EstadoPago desde, EstadoPago hacia) {
        for (Pago p : porOrden.values()) {
            if (p.pagoId().equals(pagoId) && p.estado() == desde) {
                porOrden.put(p.ordenId(), new Pago(p.pagoId(), p.ordenId(), p.reservaId(), p.montoCentavos(),
                        p.moneda(), hacia, p.motivo(), p.aprobarEn(), p.creadoEn()));
                return true;
            }
        }
        return false;
    }

    @Override
    public void registrar(EventoPagos evento) {
        eventos.add(evento);
    }

    @Override
    public <T> T ejecutar(Supplier<T> trabajo) {
        return trabajo.get();
    }

    List<EventoPagos> eventos() {
        return List.copyOf(eventos);
    }

    /** Reloj que solo avanza cuando la prueba lo pide. */
    static final class Reloj extends Clock {

        private Instant ahora;

        Reloj(Instant inicio) {
            this.ahora = inicio;
        }

        void avanzar(Duration duracion) {
            ahora = ahora.plus(duracion);
        }

        @Override
        public Instant instant() {
            return ahora;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zona) {
            return this;
        }
    }
}
