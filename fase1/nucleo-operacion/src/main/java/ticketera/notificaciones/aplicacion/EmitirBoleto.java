package ticketera.notificaciones.aplicacion;

import static ticketera.notificaciones.dominio.ErrorNotificaciones.requerido;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import ticketera.notificaciones.aplicacion.puertos.GeneradorQr;
import ticketera.notificaciones.aplicacion.puertos.PublicadorEventos;
import ticketera.notificaciones.aplicacion.puertos.RepositorioBoletos;
import ticketera.notificaciones.aplicacion.puertos.Transacciones;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.notificaciones.dominio.BoletoEmitido;
import ticketera.notificaciones.dominio.ErrorNotificaciones;
import ticketera.notificaciones.dominio.ErrorNotificaciones.Motivo;

/**
 * Puerto que Notificaciones ofrece al orquestador de Órdenes.
 *
 * <p><b>Precondición:</b> se llama solo después de que Inventario confirmó la reserva (el asiento quedó VENDIDO).
 * Un pago aprobado no basta: si la reserva venció antes, no hay compra y no se emite boleto.
 *
 * <p>Es idempotente aunque Redis esté vacío: repetir la misma compra devuelve el boleto ya emitido sin publicar
 * otro evento, porque la unicidad la garantiza PostgreSQL.
 */
public class EmitirBoleto {

    public record CompraConfirmada(UUID ordenId, UUID reservaId, String eventoId, String asientoId, String compradorId) {
    }

    /** nuevo es false cuando el boleto ya existía y esta llamada no cambió nada */
    public record Resultado(Boleto boleto, boolean nuevo) {
    }

    /** BYTES_DEL_SECRETO da 128 bits aleatorios al código QR */
    private static final int BYTES_DEL_SECRETO = 16;

    private final RepositorioBoletos boletos;
    private final PublicadorEventos eventos;
    private final GeneradorQr qr;
    private final Transacciones transacciones;
    private final Clock reloj;
    private final SecureRandom azar = new SecureRandom();

    public EmitirBoleto(RepositorioBoletos boletos, PublicadorEventos eventos, GeneradorQr qr,
            Transacciones transacciones, Clock reloj) {
        this.boletos = boletos;
        this.eventos = eventos;
        this.qr = qr;
        this.transacciones = transacciones;
        this.reloj = reloj;
    }

    public Resultado ejecutar(CompraConfirmada compra) {
        requerido(compra, "compra");
        UUID boletoId = UUID.randomUUID();
        Boleto candidato = new Boleto(boletoId, compra.ordenId(), compra.reservaId(), compra.eventoId(),
                compra.asientoId(), compra.compradorId(), Boleto.codigoPara(boletoId, secreto()),
                reloj.instant().truncatedTo(ChronoUnit.MILLIS));
        String imagen = qr.svg(candidato.codigoQr());

        return transacciones.ejecutar(() -> {
            if (boletos.insertarSiNoExiste(candidato, imagen)) {
                eventos.registrar(BoletoEmitido.de(candidato));
                return new Resultado(candidato, true);
            }
            Boleto previo = boletos.buscarPorOrden(compra.ordenId())
                    .orElseThrow(() -> new ErrorNotificaciones(Motivo.ASIENTO_YA_EMITIDO,
                            "el asiento " + compra.asientoId() + " del evento " + compra.eventoId()
                                    + " o la reserva " + compra.reservaId() + " ya tiene boleto de otra orden"));
            if (!previo.esDeLaMismaCompra(compra.ordenId(), compra.reservaId(), compra.eventoId(),
                    compra.asientoId(), compra.compradorId())) {
                throw new ErrorNotificaciones(Motivo.ORDEN_CON_OTROS_DATOS,
                        "la orden " + compra.ordenId() + " ya tiene un boleto con otros datos");
            }
            return new Resultado(previo, false);
        });
    }

    private String secreto() {
        byte[] bytes = new byte[BYTES_DEL_SECRETO];
        azar.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
