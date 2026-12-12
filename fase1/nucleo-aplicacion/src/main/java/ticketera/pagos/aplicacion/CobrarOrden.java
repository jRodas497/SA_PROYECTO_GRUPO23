package ticketera.pagos.aplicacion;

import static ticketera.pagos.dominio.ErrorPagos.requerido;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import ticketera.pagos.aplicacion.puertos.PublicadorEventos;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.pagos.dominio.Pago;
import ticketera.pagos.dominio.PagoAprobado;
import ticketera.pagos.dominio.PagoRechazado;
import ticketera.pagos.dominio.ModoDeCobro;

/**
 * Cobra una orden con la pasarela simulada. Se llama al consumir OrdenCreada, que es la solicitud de pago.
 *
 * <p>Es idempotente por orden: si la orden ya tiene pago, lo devuelve sin cobrar otra vez ni registrar otro evento,
 * aunque Redis haya perdido la marca del mensaje. El pago y su evento se guardan en la misma transacción.
 */
public class CobrarOrden {

    public record SolicitudDeCobro(UUID ordenId, UUID reservaId, long montoCentavos, String moneda) {
    }

    private final RepositorioPagos pagos;
    private final PublicadorEventos publicador;
    private final Transacciones transacciones;
    private final ModoDeCobro modo;
    private final Duration retrasoTardio;
    private final Clock reloj;

    public CobrarOrden(RepositorioPagos pagos, PublicadorEventos publicador, Transacciones transacciones,
            ModoDeCobro modo, Duration retrasoTardio, Clock reloj) {
        this.pagos = pagos;
        this.publicador = publicador;
        this.transacciones = transacciones;
        this.modo = requerido(modo, "modo");
        this.retrasoTardio = requerido(retrasoTardio, "retrasoTardio");
        this.reloj = reloj;
    }

    public Pago ejecutar(SolicitudDeCobro solicitud) {
        requerido(solicitud, "solicitud");
        UUID ordenId = requerido(solicitud.ordenId(), "ordenId");

        Optional<Pago> existente = pagos.buscarPorOrden(ordenId);
        if (existente.isPresent()) {
            return existente.get();
        }

        Instant ahora = reloj.instant();
        Pago pago = Pago.cobrar(UUID.randomUUID(), ordenId, solicitud.reservaId(), solicitud.montoCentavos(),
                solicitud.moneda(), modo, retrasoTardio, ahora);

        return transacciones.ejecutar(() -> {
            if (!pagos.insertarSiNoExiste(pago)) {
                return pagos.buscarPorOrden(ordenId).orElseThrow();
            }
            switch (pago.estado()) {
                case APROBADO -> publicador.registrar(PagoAprobado.de(pago, ahora));
                case RECHAZADO -> publicador.registrar(PagoRechazado.de(pago, ahora));
                case PENDIENTE, REVERTIDO -> {
                    // PENDIENTE: el evento lo registra AprobarPagosTardios cuando llegue su hora
                }
            }
            return pago;
        });
    }
}
