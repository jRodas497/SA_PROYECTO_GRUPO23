package ticketera.plataforma.configuracion;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import ticketera.catalogo.aplicacion.EventoConPrecios;
import ticketera.catalogo.aplicacion.ListarAsientosDeEvento;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;

/**
 * SemillaDeInventario copia al inventario, en cada arranque, los asientos que Catálogo define para cada evento.
 *
 * <ul>
 *   <li>Catálogo es el dueño de los asientos físicos; Inventario recibe los de cada evento con los mismos ids por su
 *       puerto {@link InicializarAsientos}. Ningún módulo lee las tablas del otro: el puente vive en la composición.</li>
 *   <li>Es idempotente: un asiento que ya existe no se toca, así que repetirla no libera reservas ni ventas.</li>
 *   <li>Corre al terminar de crear los beans y antes de que el servidor gRPC acepte llamadas, para que nunca haya un
 *       momento en que el monolito esté listo con el inventario vacío.</li>
 *   <li>Si falla un evento, lo registra y sigue con los demás; el siguiente arranque lo vuelve a intentar.</li>
 * </ul>
 */
public class SemillaDeInventario implements SmartInitializingSingleton {

    /** LOG registra cuántos asientos nuevos quedaron por evento y las fallas */
    private static final Logger LOG = LoggerFactory.getLogger(SemillaDeInventario.class);

    private final ListarEventos listarEventos;
    private final ListarAsientosDeEvento listarAsientos;
    private final InicializarAsientos inicializarAsientos;

    /** SemillaDeInventario recibe los casos de uso de Catálogo que leen y el puerto de Inventario que escribe */
    public SemillaDeInventario(ListarEventos listarEventos, ListarAsientosDeEvento listarAsientos,
            InicializarAsientos inicializarAsientos) {
        this.listarEventos = listarEventos;
        this.listarAsientos = listarAsientos;
        this.inicializarAsientos = inicializarAsientos;
    }

    /** afterSingletonsInstantiated siembra al arrancar, después de las migraciones y antes de abrir el servidor */
    @Override
    public void afterSingletonsInstantiated() {
        sembrar();
    }

    /** sembrar recorre la cartelera y devuelve cuántos asientos nuevos quedaron DISPONIBLE en total */
    int sembrar() {
        int nuevosEnTotal = 0;
        for (EventoConPrecios cartelera : listarEventos.ejecutar()) {
            String eventoId = cartelera.evento().id();
            try {
                List<DatosAsiento> datos = listarAsientos.ejecutar(eventoId).stream()
                        .map(a -> new DatosAsiento(a.id(), a.zonaId(), a.seccion(), a.fila(), a.numero()))
                        .toList();
                int nuevos = inicializarAsientos.ejecutar(eventoId, datos);
                nuevosEnTotal += nuevos;
                LOG.atInfo().addKeyValue("modulo", "inventario").addKeyValue("operacion", "sembrarAsientos")
                        .addKeyValue("eventoId", eventoId).addKeyValue("asientos", datos.size())
                        .addKeyValue("nuevos", nuevos).addKeyValue("resultado", "OK")
                        .log("Asientos del evento sembrados en el inventario");
            } catch (RuntimeException falla) {
                LOG.atError().addKeyValue("modulo", "inventario").addKeyValue("operacion", "sembrarAsientos")
                        .addKeyValue("eventoId", eventoId).addKeyValue("resultado", "EXCEPCION").setCause(falla)
                        .log("No se pudieron sembrar los asientos del evento; se reintentará en el próximo arranque");
            }
        }
        return nuevosEnTotal;
    }
}
