package ticketera.catalogo.dominio;

/** PrecioDeZona es lo que cuesta un asiento de una zona en un evento */
public record PrecioDeZona(String eventoId, Zona zona, Dinero precio) {

    /** PrecioDeZona rechaza el id de evento vacío, y exige la zona y el precio */
    public PrecioDeZona {
        Requerido.texto(eventoId, "id del evento");
        Requerido.valor(zona, "zona");
        Requerido.valor(precio, "precio");
    }
}
