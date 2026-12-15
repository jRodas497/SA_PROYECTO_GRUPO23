package ticketera.catalogo.dominio;

/** Zona es una división de un lugar que agrupa asientos con el mismo precio en cada evento */
public record Zona(String id, String lugarId, String nombre) {

    /** Zona rechaza los ids y el nombre vacíos */
    public Zona {
        Requerido.texto(id, "id de la zona");
        Requerido.texto(lugarId, "id del lugar");
        Requerido.texto(nombre, "nombre de la zona");
    }
}
