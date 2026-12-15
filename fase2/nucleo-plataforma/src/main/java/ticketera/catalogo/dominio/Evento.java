package ticketera.catalogo.dominio;

import java.time.Instant;

/** Evento es una presentación programada en un lugar y en un instante determinado */
public record Evento(String id, String nombre, Lugar lugar, Instant fecha) {

    /** Evento rechaza el id y el nombre vacíos, y exige el lugar y la fecha */
    public Evento {
        Requerido.texto(id, "id del evento");
        Requerido.texto(nombre, "nombre del evento");
        Requerido.valor(lugar, "lugar del evento");
        Requerido.valor(fecha, "fecha del evento");
    }
}
