package ticketera.pagos.aplicacion;

import java.time.Clock;
import java.time.Instant;
import ticketera.pagos.aplicacion.puertos.PublicadorEventos;
import ticketera.pagos.aplicacion.puertos.RepositorioPagos;
import ticketera.pagos.aplicacion.puertos.Transacciones;
import ticketera.pagos.dominio.Pago;
import ticketera.pagos.dominio.PagoAprobado;

/**
 * Tarea periódica del modo APROBAR_TARDE: aprueba los pagos pendientes cuya hora llegó y registra un PagoAprobado
 * por cada uno. La aprobación es condicional (PENDIENTE → APROBADO), así que dos pasadas no aprueban dos veces.
 */
public class AprobarPagosTardios {

    private static final int LOTE = 100;

    private final RepositorioPagos pagos;
    private final PublicadorEventos publicador;
    private final Transacciones transacciones;
    private final Clock reloj;

    public AprobarPagosTardios(RepositorioPagos pagos, PublicadorEventos publicador, Transacciones transacciones,
            Clock reloj) {
        this.pagos = pagos;
        this.publicador = publicador;
        this.transacciones = transacciones;
        this.reloj = reloj;
    }

    /** Devuelve cuántos pagos aprobó en esta pasada. */
    public int ejecutar() {
        Instant ahora = reloj.instant();
        int aprobados = 0;
        for (Pago pago : pagos.pendientesPorAprobar(ahora, LOTE)) {
            boolean aprobado = transacciones.ejecutar(() -> {
                if (!pagos.aprobarSiPendiente(pago.pagoId(), ahora)) {
                    return false;
                }
                publicador.registrar(PagoAprobado.de(pago, ahora));
                return true;
            });
            if (aprobado) {
                aprobados++;
            }
        }
        return aprobados;
    }
}
