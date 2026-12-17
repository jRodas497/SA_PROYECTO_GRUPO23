package ticketera.ordenes.aplicacion;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import ticketera.ordenes.aplicacion.puertos.PublicadorEventos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.Transacciones;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;
import ticketera.ordenes.dominio.OrdenCreada;

/**
 * Esquema ordenes en memoria para probar los casos de uso: una orden por reserva, como el UNIQUE de la tabla,
 * transiciones condicionadas como el UPDATE ... WHERE estado, un historial de pasos y una transacción que deshace
 * las órdenes y los eventos si el trabajo falla.
 */
final class OrdenesEnMemoria implements RepositorioOrdenes, PublicadorEventos, Transacciones {

    private final Map<UUID, Orden> porId = new HashMap<>();
    private final Map<UUID, Instant> actualizadaEn = new HashMap<>();
    private final Set<UUID> conCobroSolicitado = new HashSet<>();
    private final Set<UUID> porLiberar = new HashSet<>();
    private final List<String> historial = new ArrayList<>();
    private final List<OrdenCreada> eventos = new ArrayList<>();

    @Override
    public synchronized boolean insertarSiNoExiste(Orden orden) {
        if (buscarPorReserva(orden.reservaId()).isPresent()) {
            return false;
        }
        porId.put(orden.ordenId(), orden);
        actualizadaEn.put(orden.ordenId(), orden.creadaEn());
        return true;
    }

    @Override
    public synchronized Optional<Orden> buscar(UUID ordenId) {
        return Optional.ofNullable(porId.get(ordenId));
    }

    @Override
    public synchronized Optional<Orden> buscarPorReserva(UUID reservaId) {
        return porId.values().stream().filter(o -> o.reservaId().equals(reservaId)).findFirst();
    }

    @Override
    public synchronized boolean transicionar(UUID ordenId, EstadoOrden desde, EstadoOrden hacia, String motivo,
            Instant ahora) {
        Orden actual = porId.get(ordenId);
        if (actual == null || actual.estado() != desde) {
            return false;
        }
        guardar(actual.pasarA(hacia), desde, motivo, ahora);
        if (hacia == EstadoOrden.RECHAZADA) {
            porLiberar.add(ordenId);
        }
        return true;
    }

    @Override
    public synchronized boolean completar(UUID ordenId, String boletoId, Instant ahora) {
        Orden actual = porId.get(ordenId);
        if (actual == null || actual.estado() != EstadoOrden.PENDIENTE_BOLETO) {
            return false;
        }
        guardar(actual.completar(boletoId), EstadoOrden.PENDIENTE_BOLETO, "BOLETO_EMITIDO", ahora);
        return true;
    }

    @Override
    public synchronized void marcarCobroSolicitado(UUID ordenId, Instant ahora) {
        conCobroSolicitado.add(ordenId);
    }

    @Override
    public synchronized List<Orden> sinCobroSolicitado(Instant ahora, int limite) {
        return porId.values().stream()
                .filter(o -> o.estado() == EstadoOrden.PENDIENTE_PAGO && !conCobroSolicitado.contains(o.ordenId()))
                .filter(o -> o.reservaExpiraEn().isAfter(ahora))
                .sorted(Comparator.comparing(Orden::creadaEn))
                .limit(limite)
                .toList();
    }

    @Override
    public synchronized List<Orden> detenidas(Instant sinCambiosDesde, int limite, Set<EstadoOrden> estados) {
        return porId.values().stream()
                .filter(o -> estados.contains(o.estado()))
                .filter(o -> actualizadaEn.get(o.ordenId()).isBefore(sinCambiosDesde))
                .sorted(Comparator.comparing(o -> actualizadaEn.get(o.ordenId())))
                .limit(limite)
                .toList();
    }

    @Override
    public synchronized List<Orden> conLiberacionPendiente(Instant sinCambiosDesde, int limite) {
        return porLiberar.stream()
                .filter(id -> actualizadaEn.get(id).isBefore(sinCambiosDesde))
                .sorted(Comparator.comparing(actualizadaEn::get))
                .limit(limite)
                .map(porId::get)
                .toList();
    }

    @Override
    public synchronized boolean terminarLiberacion(UUID ordenId, Instant ahora) {
        if (!porLiberar.remove(ordenId)) {
            return false;
        }
        actualizadaEn.put(ordenId, ahora);
        return true;
    }

    @Override
    public Optional<String> correlacion(UUID ordenId) {
        return Optional.empty();
    }

    @Override
    public synchronized void registrar(OrdenCreada evento) {
        eventos.add(evento);
    }

    @Override
    public synchronized <T> T ejecutar(Supplier<T> trabajo) {
        Map<UUID, Orden> ordenesAntes = new HashMap<>(porId);
        List<OrdenCreada> eventosAntes = new ArrayList<>(eventos);
        try {
            return trabajo.get();
        } catch (RuntimeException e) {
            porId.clear();
            porId.putAll(ordenesAntes);
            eventos.clear();
            eventos.addAll(eventosAntes);
            throw e;
        }
    }

    /** forzar deja la orden en un estado, como si un proceso anterior se hubiera detenido ahí */
    synchronized void forzar(Orden orden, Instant actualizada) {
        porId.put(orden.ordenId(), orden);
        actualizadaEn.put(orden.ordenId(), actualizada);
    }

    /** liberacionPendiente indica si la orden sigue con la liberación del asiento por hacer */
    synchronized boolean liberacionPendiente(UUID ordenId) {
        return porLiberar.contains(ordenId);
    }

    /** envejecer retrocede la última actualización de la orden, como si hubiera pasado el tiempo */
    synchronized void envejecer(UUID ordenId, Instant actualizada) {
        actualizadaEn.put(ordenId, actualizada);
    }

    synchronized List<OrdenCreada> eventos() {
        return List.copyOf(eventos);
    }

    synchronized int cantidad() {
        return porId.size();
    }

    /** historial devuelve los pasos de una orden como "DESDE->HACIA motivo" */
    synchronized List<String> historial(UUID ordenId) {
        String prefijo = ordenId + " ";
        return historial.stream().filter(p -> p.startsWith(prefijo)).map(p -> p.substring(prefijo.length())).toList();
    }

    private void guardar(Orden nueva, EstadoOrden desde, String motivo, Instant ahora) {
        porId.put(nueva.ordenId(), nueva);
        actualizadaEn.put(nueva.ordenId(), ahora);
        historial.add(nueva.ordenId() + " " + desde + "->" + nueva.estado() + " " + motivo);
    }
}
