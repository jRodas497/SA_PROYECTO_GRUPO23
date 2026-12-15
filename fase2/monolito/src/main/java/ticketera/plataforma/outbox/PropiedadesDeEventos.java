package ticketera.plataforma.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** PropiedadesDeEventos reúne la configuración ticketera.eventos del publicador de la Outbox */
@ConfigurationProperties("ticketera.eventos")
public record PropiedadesDeEventos(
        String servidores,
        String registroUrl,
        Duration intervalo,
        int lote,
        int maximoIntentos,
        Duration refrescoTablas,
        Duration tiempoEnvio) {

    /** PropiedadesDeEventos rechaza al arrancar los valores ausentes o que no son positivos */
    public PropiedadesDeEventos {
        exigir(servidores != null && !servidores.isBlank(), "servidores");
        exigir(registroUrl != null && !registroUrl.isBlank(), "registro-url");
        exigir(positiva(intervalo), "intervalo");
        exigir(lote > 0, "lote");
        exigir(maximoIntentos > 0, "maximo-intentos");
        exigir(positiva(refrescoTablas), "refresco-tablas");
        exigir(positiva(tiempoEnvio), "tiempo-envio");
    }

    /** positiva indica si la duración existe y es mayor que cero */
    private static boolean positiva(Duration duracion) {
        return duracion != null && duracion.isPositive();
    }

    /** exigir falla con el nombre de la propiedad que no es válida */
    private static void exigir(boolean valido, String propiedad) {
        if (!valido) {
            throw new IllegalArgumentException("Falta o no es válida la propiedad ticketera.eventos." + propiedad);
        }
    }
}
