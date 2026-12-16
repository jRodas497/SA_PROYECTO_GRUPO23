package ticketera.inventario.aplicacion.puertos;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import ticketera.inventario.dominio.AsientoEvento;

/**
 * Persistencia de los asientos por evento. Los métodos "...Si..." son actualizaciones condicionales atómicas:
 * devuelven true solo si esta llamada hizo el cambio. Así, entre llamadas simultáneas sobre el mismo asiento,
 * gana una sola.
 */
public interface RepositorioAsientos {

    Optional<AsientoEvento> buscar(String eventoId, String asientoId);

    List<AsientoEvento> listar(String eventoId);

    /** Asientos DISPONIBLE por zona; las zonas sin disponibles aparecen con 0. */
    Map<String, Long> disponiblesPorZona(String eventoId);

    /** Inserta los asientos que no existan y devuelve cuántos insertó. */
    int insertarSiNoExisten(List<AsientoEvento> asientos);

    /** DISPONIBLE → RESERVADO por esta reserva. */
    boolean reservarSiDisponible(String eventoId, String asientoId, UUID reservaId);

    /** RESERVADO por esta reserva → VENDIDO. */
    boolean venderSiReservadoPor(String eventoId, String asientoId, UUID reservaId);

    /** RESERVADO por esta reserva → DISPONIBLE. Nunca toca un asiento que ya es de otra reserva. */
    boolean liberarSiReservadoPor(String eventoId, String asientoId, UUID reservaId);
}
