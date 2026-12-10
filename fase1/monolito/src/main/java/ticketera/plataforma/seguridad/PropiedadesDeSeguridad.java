package ticketera.plataforma.seguridad;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** PropiedadesDeSeguridad reúne el emisor esperado, la dirección de las llaves públicas, la audiencia de los tokens y el límite de la descarga de llaves; el emisor y las llaves pueden estar en direcciones distintas */
@ConfigurationProperties(prefix = "ticketera.seguridad")
public record PropiedadesDeSeguridad(String emisor, String jwksUri, String audiencia, Duration jwksTiempoLimite) {

    /** PropiedadesDeSeguridad rechaza los valores vacíos o sin sentido para que el arranque falle con el nombre de la propiedad */
    public PropiedadesDeSeguridad {
        exigir(emisor, "ticketera.seguridad.emisor");
        exigir(jwksUri, "ticketera.seguridad.jwks-uri");
        exigir(audiencia, "ticketera.seguridad.audiencia");
        if (jwksTiempoLimite == null || jwksTiempoLimite.toMillis() < 1) {
            throw new IllegalArgumentException("La propiedad ticketera.seguridad.jwks-tiempo-limite debe ser de al menos 1 ms");
        }
    }

    /** exigir recibe un valor y el nombre de su propiedad, y lanza una excepción si el valor está vacío */
    private static void exigir(String valor, String propiedad) {
        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException("La propiedad " + propiedad + " no puede estar vacía");
        }
    }
}
