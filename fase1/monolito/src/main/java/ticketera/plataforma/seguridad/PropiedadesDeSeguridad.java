package ticketera.plataforma.seguridad;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** PropiedadesDeSeguridad reúne el emisor esperado, la dirección de las llaves públicas y la audiencia de los tokens; el emisor y las llaves pueden estar en direcciones distintas */
@ConfigurationProperties(prefix = "ticketera.seguridad")
public record PropiedadesDeSeguridad(String emisor, String jwksUri, String audiencia) {

    /** PropiedadesDeSeguridad rechaza los valores vacíos para que el arranque falle con el nombre de la propiedad */
    public PropiedadesDeSeguridad {
        exigir(emisor, "ticketera.seguridad.emisor");
        exigir(jwksUri, "ticketera.seguridad.jwks-uri");
        exigir(audiencia, "ticketera.seguridad.audiencia");
    }

    /** exigir recibe un valor y el nombre de su propiedad, y lanza una excepción si el valor está vacío */
    private static void exigir(String valor, String propiedad) {
        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException("La propiedad " + propiedad + " no puede estar vacía");
        }
    }
}
