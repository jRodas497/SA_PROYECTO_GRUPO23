package ticketera.inventario.aplicacion;

import static ticketera.inventario.dominio.ErrorInventario.requerido;

import java.util.List;
import java.util.Map;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.dominio.AsientoEvento;

/**
 * Lecturas de disponibilidad: los asientos de un evento (RPC ObtenerDisponibilidad) y el conteo por zona
 * (puerto para Catálogo, que así no lee las tablas de Inventario).
 */
public class ConsultarDisponibilidad {

    private final RepositorioAsientos asientos;

    public ConsultarDisponibilidad(RepositorioAsientos asientos) {
        this.asientos = asientos;
    }

    public List<AsientoEvento> asientos(String eventoId) {
        return asientos.listar(requerido(eventoId, "eventoId"));
    }

    public Map<String, Long> disponiblesPorZona(String eventoId) {
        return asientos.disponiblesPorZona(requerido(eventoId, "eventoId"));
    }
}
