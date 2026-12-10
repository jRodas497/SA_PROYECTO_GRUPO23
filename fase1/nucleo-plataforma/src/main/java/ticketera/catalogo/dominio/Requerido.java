package ticketera.catalogo.dominio;

/** Requerido agrupa las validaciones de datos obligatorios que comparte Catálogo */
public final class Requerido {

    /** Requerido impide crear instancias porque solo expone validaciones */
    private Requerido() {
    }

    /** texto devuelve el valor recibido y rechaza el que sea nulo o esté en blanco */
    public static String texto(String valor, String nombre) {
        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException(nombre + " no puede estar vacío");
        }
        return valor;
    }

    /** valor devuelve el objeto recibido y rechaza el que sea nulo */
    public static <T> T valor(T valor, String nombre) {
        if (valor == null) {
            throw new IllegalArgumentException(nombre + " es obligatorio");
        }
        return valor;
    }
}
