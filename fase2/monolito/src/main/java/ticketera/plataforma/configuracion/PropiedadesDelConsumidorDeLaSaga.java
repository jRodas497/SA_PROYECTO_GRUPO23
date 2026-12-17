package ticketera.plataforma.configuracion;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * PropiedadesDelConsumidorDeLaSaga reúne la configuración ticketera.ordenes.saga.consumidor: cuántos eventos trae cada
 * poll, cuánto puede pasar entre dos polls antes de que Kafka dé por caído al consumidor y cuánto del lote se
 * atiende antes de cortarlo
 */
@ConfigurationProperties("ticketera.ordenes.saga.consumidor")
public record PropiedadesDelConsumidorDeLaSaga(
        int maxPollRegistros,
        Duration maxPollIntervalo,
        Duration presupuestoPoll) {

    /**
     * PropiedadesDelConsumidorDeLaSaga rechaza al arrancar un número de eventos menor que uno, una duración que falta
     * o no es positiva y un presupuesto mayor que la mitad del intervalo, porque así queda margen para el evento que
     * está en curso cuando se agota
     */
    public PropiedadesDelConsumidorDeLaSaga {
        if (maxPollRegistros < 1) {
            throw new IllegalArgumentException("ticketera.ordenes.saga.consumidor.max-poll-registros debe ser al"
                    + " menos 1 y es " + maxPollRegistros);
        }
        exigirPositiva(maxPollIntervalo, "max-poll-intervalo");
        exigirPositiva(presupuestoPoll, "presupuesto-poll");
        if (presupuestoPoll.compareTo(maxPollIntervalo.dividedBy(2)) > 0) {
            throw new IllegalArgumentException("ticketera.ordenes.saga.consumidor.presupuesto-poll (" + presupuestoPoll
                    + ") no puede ser mayor que la mitad de max-poll-intervalo (" + maxPollIntervalo + ")");
        }
    }

    /** exigirPositiva falla con el nombre de la propiedad que falta o no es mayor que cero */
    private static void exigirPositiva(Duration valor, String propiedad) {
        if (valor == null || valor.isZero() || valor.isNegative()) {
            throw new IllegalArgumentException(
                    "ticketera.ordenes.saga.consumidor." + propiedad + " debe ser mayor que cero y es " + valor);
        }
    }
}
