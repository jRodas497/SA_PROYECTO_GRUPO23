package ticketera.inventario.aplicacion;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.EventoInventario;
import ticketera.inventario.dominio.Reserva;

/**
 * Doble de prueba de los cuatro puertos de salida. Aplica las mismas reglas que el adaptador JDBC,
 * pero usando los métodos del dominio; la atomicidad real la prueban ConcurrenciaReservaTest e InventarioJdbcTest contra PostgreSQL.
 */
final class InventarioEnMemoria implements RepositorioAsientos, RepositorioReservas, PublicadorEventos, Transacciones {

    private final Map<String, AsientoEvento> asientos = new LinkedHashMap<>();
    private final Map<UUID, Reserva> reservas = new LinkedHashMap<>();
    final List<EventoInventario> eventos = new ArrayList<>();

    private static String llave(String eventoId, String asientoId) {
        return eventoId + "/" + asientoId;
    }

    @Override
    public synchronized <T> T ejecutar(Supplier<T> trabajo) {
        return trabajo.get();
    }

    @Override
    public void registrar(EventoInventario evento) {
        eventos.add(evento);
    }

    @Override
    public Optional<AsientoEvento> buscar(String eventoId, String asientoId) {
        return Optional.ofNullable(asientos.get(llave(eventoId, asientoId)));
    }

    @Override
    public List<AsientoEvento> listar(String eventoId) {
        return asientos.values().stream().filter(a -> a.eventoId().equals(eventoId)).toList();
    }

    @Override
    public Map<String, Long> disponiblesPorZona(String eventoId) {
        Map<String, Long> conteo = new TreeMap<>();
        listar(eventoId).forEach(a -> conteo.merge(a.zonaId(), a.estado() == EstadoAsiento.DISPONIBLE ? 1L : 0L, Long::sum));
        return conteo;
    }

    @Override
    public int insertarSiNoExisten(List<AsientoEvento> nuevos) {
        int insertados = 0;
        for (AsientoEvento a : nuevos) {
            if (asientos.putIfAbsent(llave(a.eventoId(), a.asientoId()), a) == null) {
                insertados++;
            }
        }
        return insertados;
    }

    @Override
    public boolean reservarSiDisponible(String eventoId, String asientoId, UUID reservaId) {
        AsientoEvento a = asientos.get(llave(eventoId, asientoId));
        if (a == null || a.estado() != EstadoAsiento.DISPONIBLE) {
            return false;
        }
        asientos.put(llave(eventoId, asientoId), a.reservar(reservaId));
        return true;
    }

    @Override
    public boolean venderSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
        AsientoEvento a = asientos.get(llave(eventoId, asientoId));
        if (a == null || a.estado() != EstadoAsiento.RESERVADO || !a.apuntaA(reservaId)) {
            return false;
        }
        asientos.put(llave(eventoId, asientoId), a.vender(reservaId));
        return true;
    }

    @Override
    public boolean liberarSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
        AsientoEvento a = asientos.get(llave(eventoId, asientoId));
        if (a == null) {
            return false;
        }
        AsientoEvento libre = a.liberar(reservaId);
        asientos.put(llave(eventoId, asientoId), libre);
        return libre != a;
    }

    @Override
    public void insertar(Reserva reserva) {
        reservas.put(reserva.reservaId(), reserva);
    }

    @Override
    public Optional<Reserva> buscar(UUID reservaId) {
        return Optional.ofNullable(reservas.get(reservaId));
    }

    @Override
    public Optional<Reserva> buscarPorSolicitud(String compradorId, String requestId) {
        return reservas.values().stream()
                .filter(r -> r.compradorId().equals(compradorId) && r.requestId().equals(requestId))
                .findFirst();
    }

    @Override
    public boolean confirmarSiVigente(UUID reservaId, UUID ordenId, Instant ahora) {
        Reserva r = reservas.get(reservaId);
        if (r == null || !r.vigente(ahora)) {
            return false;
        }
        reservas.put(reservaId, r.confirmar(ordenId, ahora));
        return true;
    }

    @Override
    public boolean liberarSiActiva(UUID reservaId, Instant ahora) {
        Reserva r = reservas.get(reservaId);
        if (r == null || r.estado() != EstadoReserva.ACTIVA) {
            return false;
        }
        reservas.put(reservaId, r.liberar());
        return true;
    }

    @Override
    public boolean expirarSiVencida(UUID reservaId, Instant ahora) {
        Reserva r = reservas.get(reservaId);
        if (r == null || !r.vencida(ahora)) {
            return false;
        }
        reservas.put(reservaId, r.expirar(ahora));
        return true;
    }

    @Override
    public List<UUID> vencidas(Instant ahora, int limite) {
        return reservas.values().stream().filter(r -> r.vencida(ahora)).map(Reserva::reservaId).limit(limite).toList();
    }
}
