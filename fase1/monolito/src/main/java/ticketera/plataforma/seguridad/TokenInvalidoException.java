package ticketera.plataforma.seguridad;

/** TokenInvalidoException indica que un token no se acepta; su mensaje es un motivo fijo que no incluye el token ni texto de la biblioteca */
public class TokenInvalidoException extends RuntimeException {

    /** Categoria clasifica la falla para los registros; hacia el cliente todas las categorías se responden igual */
    public enum Categoria {

        /** FIRMA indica que la firma o su algoritmo no se pueden verificar con las llaves publicadas */
        FIRMA("la firma no se puede verificar con las llaves publicadas"),

        /** EMISOR indica que el iss no es el configurado */
        EMISOR("el emisor no es el esperado"),

        /** AUDIENCIA indica que el aud no contiene la audiencia configurada */
        AUDIENCIA("la audiencia no incluye a este servicio"),

        /** VENCIDO indica que el momento actual está fuera de la vigencia del token */
        VENCIDO("el token está fuera de su periodo de vigencia"),

        /** MALFORMADO indica que el token no es un JWT firmado o le faltan datos obligatorios */
        MALFORMADO("el token no tiene un formato válido o le faltan datos"),

        /** JWKS_INALCANZABLE indica que no se pudieron obtener las llaves públicas */
        JWKS_INALCANZABLE("no se pudieron obtener las llaves públicas");

        private final String motivo;

        /** Categoria asocia cada categoría con su motivo */
        Categoria(String motivo) {
            this.motivo = motivo;
        }

        /** motivo devuelve la explicación fija de la categoría */
        public String motivo() {
            return motivo;
        }
    }

    private final Categoria categoria;

    /** TokenInvalidoException recibe la categoría de la falla y usa su motivo como mensaje, sin causa encadenada */
    public TokenInvalidoException(Categoria categoria) {
        super(categoria.motivo());
        this.categoria = categoria;
    }

    /** categoria devuelve la clasificación de la falla */
    public Categoria categoria() {
        return categoria;
    }
}
