package ticketera.catalogo.dominio;

/** Asiento es un puesto físico de un lugar, ubicado por zona, sección, fila y número */
public record Asiento(String id, String lugarId, String zonaId, String seccion, String fila, int numero) {

    /** Asiento rechaza los ids, la sección y la fila vacíos, y los números menores que uno */
    public Asiento {
        Requerido.texto(id, "id del asiento");
        Requerido.texto(lugarId, "id del lugar");
        Requerido.texto(zonaId, "id de la zona");
        Requerido.texto(seccion, "sección");
        Requerido.texto(fila, "fila");
        if (numero <= 0) {
            throw new IllegalArgumentException("número debe ser positivo");
        }
    }
}
