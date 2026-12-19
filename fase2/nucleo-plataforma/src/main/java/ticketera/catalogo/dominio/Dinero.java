package ticketera.catalogo.dominio;

/** Dinero expresa un monto no negativo en la unidad menor de una moneda */
public record Dinero(String moneda, long centavos) {

    /** Dinero rechaza la moneda vacía y los montos negativos */
    public Dinero {
        Requerido.texto(moneda, "moneda");
        if (centavos < 0) {
            throw new IllegalArgumentException("centavos no puede ser negativo");
        }
    }
}
