package ticketera.notificaciones.dominio;

import java.time.Instant;
import java.util.UUID;

/**
 * Entrada de una persona con su boleto.
 *
 * @param usadoPor sub de quien escaneó
 * @param escaneoId lectura de la cámara que usó el boleto; distingue un reintento de un segundo escaneo
 */
public record UsoDeBoleto(Instant usadoEn, String usadoPor, UUID escaneoId) {

    public UsoDeBoleto {
        ErrorNotificaciones.requerido(usadoEn, "usadoEn");
        ErrorNotificaciones.requerido(usadoPor, "usadoPor");
        ErrorNotificaciones.requerido(escaneoId, "escaneoId");
    }

    /** esElMismoEscaneo indica si otra petición repite esta lectura: el mismo id, enviado por la misma persona */
    public boolean esElMismoEscaneo(UUID escaneo, String persona) {
        return escaneoId.equals(escaneo) && usadoPor.equals(persona);
    }
}
