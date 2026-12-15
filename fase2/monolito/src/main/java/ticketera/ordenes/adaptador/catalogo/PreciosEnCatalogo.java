package ticketera.ordenes.adaptador.catalogo;

import java.util.Optional;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.catalogo.dominio.PrecioDeZona;
import ticketera.ordenes.aplicacion.puertos.PreciosDeCatalogo;
import ticketera.ordenes.dominio.Dinero;

/**
 * PreciosEnCatalogo toma el precio de una zona del caso de uso ListarEventos de Catálogo, en el mismo proceso.
 * Vive en el monolito porque es el único módulo Maven que ve a la vez Catálogo y Órdenes.
 */
public class PreciosEnCatalogo implements PreciosDeCatalogo {

    private final ListarEventos listarEventos;

    /** PreciosEnCatalogo recibe el caso de uso de Catálogo que publica los precios */
    public PreciosEnCatalogo(ListarEventos listarEventos) {
        this.listarEventos = listarEventos;
    }

    /** precio busca la zona en el evento y convierte su precio al Dinero de Órdenes */
    @Override
    public Optional<Dinero> precio(String eventoId, String zonaId) {
        return listarEventos.ejecutar().stream()
                .filter(evento -> evento.evento().id().equals(eventoId))
                .flatMap(evento -> evento.precios().stream())
                .filter(precio -> precio.zona().id().equals(zonaId))
                .findFirst()
                .map(PreciosEnCatalogo::dinero);
    }

    private static Dinero dinero(PrecioDeZona precio) {
        return new Dinero(precio.precio().moneda(), precio.precio().centavos());
    }
}
