package ticketera.inventario.aplicacion;

import static ticketera.inventario.dominio.ErrorInventario.requerido;

import java.util.HashSet;
import java.util.List;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.ErrorInventario.Motivo;

/**
 * Puerto para la semilla del estadio (Integrante 1): Catálogo es dueño de los asientos físicos y le pasa a
 * Inventario los de cada evento con los mismos ids. Es idempotente: repetir la semilla no duplica ni reinicia nada.
 */
public class InicializarAsientos {

    public record DatosAsiento(String asientoId, String zonaId, String seccion, String fila, int numero) {
    }

    private final RepositorioAsientos asientos;
    private final Transacciones transacciones;

    public InicializarAsientos(RepositorioAsientos asientos, Transacciones transacciones) {
        this.asientos = asientos;
        this.transacciones = transacciones;
    }

    /** Devuelve cuántos asientos nuevos quedaron DISPONIBLE. */
    public int ejecutar(String eventoId, List<DatosAsiento> datos) {
        requerido(eventoId, "eventoId");
        requerido(datos, "asientos");
        var vistos = new HashSet<String>();
        List<AsientoEvento> nuevos = datos.stream()
                .map(d -> AsientoEvento.disponible(eventoId, d.asientoId(), d.zonaId(), d.seccion(), d.fila(), d.numero()))
                .peek(a -> {
                    if (!vistos.add(a.asientoId())) {
                        throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO, "asiento repetido: " + a.asientoId());
                    }
                })
                .toList();
        return transacciones.ejecutar(() -> asientos.insertarSiNoExisten(nuevos));
    }
}
