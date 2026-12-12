package ticketera.plataforma.eventos;

/** ErrorDeConversion indica que un contenido no cumple su esquema, así que reintentarlo no lo arregla */
public class ErrorDeConversion extends RuntimeException {

    /** ErrorDeConversion recibe la descripción del problema */
    public ErrorDeConversion(String mensaje) {
        super(mensaje);
    }
}
