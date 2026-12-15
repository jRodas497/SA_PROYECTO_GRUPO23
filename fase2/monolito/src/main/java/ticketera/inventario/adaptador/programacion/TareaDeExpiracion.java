package ticketera.inventario.adaptador.programacion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import ticketera.inventario.aplicacion.ExpirarReservas;

/** TareaDeExpiracion ejecuta ExpirarReservas cada cierto tiempo para devolver los asientos de las reservas vencidas */
public class TareaDeExpiracion {

    /** LOG registra cuántas reservas expiró cada pasada y las fallas, sin detener la tarea */
    private static final Logger LOG = LoggerFactory.getLogger(TareaDeExpiracion.class);

    private final ExpirarReservas expirarReservas;

    /** TareaDeExpiracion recibe el caso de uso que expira un lote de reservas vencidas */
    public TareaDeExpiracion(ExpirarReservas expirarReservas) {
        this.expirarReservas = expirarReservas;
    }

    /** ejecutar expira las reservas vencidas; si falla, lo registra y la pasada siguiente lo vuelve a intentar */
    @Scheduled(initialDelayString = "${ticketera.inventario.expiracion.intervalo:PT15S}",
            fixedDelayString = "${ticketera.inventario.expiracion.intervalo:PT15S}")
    public void ejecutar() {
        try {
            int expiradas = expirarReservas.ejecutar();
            if (expiradas > 0) {
                LOG.info("Reservas expiradas en esta pasada: {}", expiradas);
            }
        } catch (RuntimeException falla) {
            LOG.error("Falló la expiración de reservas", falla);
        }
    }
}
