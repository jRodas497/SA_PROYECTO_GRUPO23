package ticketera.notificaciones.aplicacion;

import static ticketera.notificaciones.dominio.ErrorNotificaciones.requerido;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import ticketera.notificaciones.aplicacion.puertos.RegistroDeEntradas;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.notificaciones.dominio.UsoDeBoleto;

/**
 * Valida un boleto en la entrada del evento y lo marca como usado una sola vez.
 *
 * <p>Un boleto solo existe si la Saga vendió el asiento con el pago aprobado, así que encontrarlo ya prueba la compra.
 *
 * <p>Es idempotente por lectura: repetir la misma lectura (mismo {@code escaneoId} y misma persona), por ejemplo cuando
 * la respuesta se perdió en la red, devuelve ACEPTADO otra vez sin cambiar nada. Cualquier otra lectura del mismo boleto
 * es un segundo escaneo y se rechaza con YA_USADO.
 */
public class ValidarBoleto {

    public record Escaneo(String codigoQr, String eventoId, UUID escaneoId, String personalId) {
    }

    public enum Decision {
        ACEPTADO,
        YA_USADO,
        OTRO_EVENTO,
        NO_RECONOCIDO
    }

    /**
     * @param boleto y uso son nulos si la decisión no es ACEPTADO ni YA_USADO
     * @param repetido es true cuando esta llamada repite una lectura ya aceptada y no cambió nada
     */
    public record Resultado(Decision decision, Boleto boleto, UsoDeBoleto uso, boolean repetido) {

        private static Resultado rechazo(Decision decision) {
            return new Resultado(decision, null, null, false);
        }
    }

    private final RegistroDeEntradas entradas;
    private final Clock reloj;

    public ValidarBoleto(RegistroDeEntradas entradas, Clock reloj) {
        this.entradas = entradas;
        this.reloj = reloj;
    }

    public Resultado ejecutar(Escaneo escaneo) {
        requerido(escaneo.codigoQr(), "codigoQr");
        requerido(escaneo.eventoId(), "eventoId");
        requerido(escaneo.escaneoId(), "escaneoId");
        requerido(escaneo.personalId(), "personalId");

        // Un QR cualquiera (un enlace, un menú) no llega a la base
        Optional<Boleto> encontrado = Boleto.tieneFormatoDeCodigo(escaneo.codigoQr())
                ? entradas.buscarPorCodigo(escaneo.codigoQr())
                : Optional.empty();
        if (encontrado.isEmpty()) {
            return Resultado.rechazo(Decision.NO_RECONOCIDO);
        }
        Boleto boleto = encontrado.get();
        if (!boleto.eventoId().equals(escaneo.eventoId())) {
            return Resultado.rechazo(Decision.OTRO_EVENTO);
        }

        var uso = new UsoDeBoleto(reloj.instant().truncatedTo(ChronoUnit.MILLIS), escaneo.personalId(),
                escaneo.escaneoId());
        if (entradas.marcarUsado(boleto.boletoId(), uso)) {
            return new Resultado(Decision.ACEPTADO, boleto, uso, false);
        }
        // Un uso guardado no se borra ni cambia, así que esta lectura no compite con nadie
        UsoDeBoleto previo = entradas.usoDe(boleto.boletoId()).orElseThrow(() -> new IllegalStateException(
                "el boleto " + boleto.boletoId() + " no se pudo marcar y no tiene uso guardado"));
        boolean repetido = previo.esElMismoEscaneo(escaneo.escaneoId(), escaneo.personalId());
        return new Resultado(repetido ? Decision.ACEPTADO : Decision.YA_USADO, boleto, previo, repetido);
    }
}
