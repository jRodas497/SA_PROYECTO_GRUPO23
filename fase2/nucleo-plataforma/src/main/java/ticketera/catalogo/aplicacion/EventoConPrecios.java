package ticketera.catalogo.aplicacion;

import java.util.List;
import ticketera.catalogo.dominio.Evento;
import ticketera.catalogo.dominio.PrecioDeZona;
import ticketera.catalogo.dominio.Requerido;

/** EventoConPrecios reúne un evento con el precio de cada una de sus zonas */
public record EventoConPrecios(Evento evento, List<PrecioDeZona> precios) {

    /** EventoConPrecios exige el evento y guarda una copia inmutable de los precios */
    public EventoConPrecios {
        Requerido.valor(evento, "evento");
        precios = List.copyOf(Requerido.valor(precios, "precios"));
    }
}
