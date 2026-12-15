package ticketera.ordenes.aplicacion.puertos;

import java.util.Optional;
import ticketera.ordenes.dominio.Dinero;

/** Precio autoritativo de una zona en un evento. Catálogo es su dueño: el cliente nunca envía el monto. */
public interface PreciosDeCatalogo {

    Optional<Dinero> precio(String eventoId, String zonaId);
}
