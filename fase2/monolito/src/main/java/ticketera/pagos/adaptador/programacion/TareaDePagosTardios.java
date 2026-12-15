package ticketera.pagos.adaptador.programacion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import ticketera.pagos.aplicacion.AprobarPagosTardios;

/** TareaDePagosTardios aprueba cada pocos segundos los pagos del modo APROBAR_TARDE cuya hora ya llegó */
public class TareaDePagosTardios {

    /** LOG registra cuántos pagos aprobó cada pasada y las fallas, sin detener la tarea */
    private static final Logger LOG = LoggerFactory.getLogger(TareaDePagosTardios.class);

    private final AprobarPagosTardios aprobarPagosTardios;

    /** TareaDePagosTardios recibe el caso de uso que aprueba un lote de pagos pendientes */
    public TareaDePagosTardios(AprobarPagosTardios aprobarPagosTardios) {
        this.aprobarPagosTardios = aprobarPagosTardios;
    }

    /** ejecutar aprueba los pagos pendientes vencidos; si falla, lo registra y la pasada siguiente lo reintenta */
    @Scheduled(initialDelayString = "${ticketera.pagos.intervalo-tardios:PT5S}",
            fixedDelayString = "${ticketera.pagos.intervalo-tardios:PT5S}")
    public void ejecutar() {
        try {
            int aprobados = aprobarPagosTardios.ejecutar();
            if (aprobados > 0) {
                LOG.atInfo().addKeyValue("modulo", "pagos").addKeyValue("operacion", "aprobarPagosTardios")
                        .addKeyValue("resultado", "OK").addKeyValue("aprobados", aprobados)
                        .log("Pagos tardíos aprobados en esta pasada");
            }
        } catch (RuntimeException falla) {
            LOG.error("Falló la aprobación de pagos tardíos", falla);
        }
    }
}
