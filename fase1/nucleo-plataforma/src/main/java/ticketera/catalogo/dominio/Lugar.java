package ticketera.catalogo.dominio;

/** Lugar es el recinto donde se realizan los eventos */
public record Lugar(String id, String nombre) {

    /** Lugar rechaza el id y el nombre vacíos */
    public Lugar {
        Requerido.texto(id, "id del lugar");
        Requerido.texto(nombre, "nombre del lugar");
    }
}
