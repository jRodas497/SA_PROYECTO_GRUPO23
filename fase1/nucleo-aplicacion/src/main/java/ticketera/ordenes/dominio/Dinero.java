package ticketera.ordenes.dominio;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;

/** Monto en centavos para no perder precisión, con su moneda (por ejemplo, GTQ). Lo fija Catálogo, no el cliente. */
public record Dinero(String moneda, long centavos) {

    public Dinero {
        requerido(moneda, "moneda");
        if (centavos < 0) {
            throw new ErrorOrdenes(Motivo.ARGUMENTO_INVALIDO, "el monto no puede ser negativo: " + centavos);
        }
    }
}
