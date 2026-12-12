package ticketera.ordenes.aplicacion;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import ticketera.ordenes.aplicacion.puertos.PublicadorEventos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.Transacciones;
import ticketera.ordenes.dominio.Orden;
import ticketera.ordenes.dominio.OrdenCreada;

/**
 * Esquema ordenes en memoria para probar los casos de uso: una orden por reserva, como el UNIQUE de la tabla, y
 * una transacción que deshace las órdenes y los eventos si el trabajo falla.
 */
final class OrdenesEnMemoria implements RepositorioOrdenes, PublicadorEventos, Transacciones {

    private final Map<UUID, Orden> porId = new HashMap<>();
    private final List<OrdenCreada> eventos = new ArrayList<>();

    @Override
    public boolean insertarSiNoExiste(Orden orden) {
        if (buscarPorReserva(orden.reservaId()).isPresent()) {
            return false;
        }
        porId.put(orden.ordenId(), orden);
        return true;
    }

    @Override
    public Optional<Orden> buscar(UUID ordenId) {
        return Optional.ofNullable(porId.get(ordenId));
    }

    @Override
    public Optional<Orden> buscarPorReserva(UUID reservaId) {
        return porId.values().stream().filter(o -> o.reservaId().equals(reservaId)).findFirst();
    }

    @Override
    public void registrar(OrdenCreada evento) {
        eventos.add(evento);
    }

    @Override
    public <T> T ejecutar(Supplier<T> trabajo) {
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

    List<OrdenCreada> eventos() {
        return List.copyOf(eventos);
    }

    int cantidad() {
        return porId.size();
    }
}
