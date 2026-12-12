package ticketera.ordenes.adaptador.inventario;

import java.util.UUID;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;

/**
 * Puerto de Órdenes sobre los casos de uso de Inventario, en el mismo proceso. Inventario abre y cierra su propia
 * transacción; este adaptador solo traduce la respuesta y los errores al lenguaje de Órdenes.
 */
public class ReservasEnInventario implements ReservasDeInventario {

    private final GestionReservas gestionReservas;

    public ReservasEnInventario(GestionReservas gestionReservas) {
        this.gestionReservas = gestionReservas;
    }

    @Override
    public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
        try {
            GestionReservas.ReservaVigente r = gestionReservas.obtenerVigente(reservaId, compradorId);
            return new ReservaVigente(r.reservaId(), r.eventoId(), r.asientoId(), r.zonaId(), r.expiresAt());
        } catch (ErrorInventario e) {
            throw new ErrorOrdenes(motivo(e.motivo()), e.getMessage());
        }
    }

    private static Motivo motivo(ErrorInventario.Motivo motivo) {
        return switch (motivo) {
            case NO_ENCONTRADO -> Motivo.NO_ENCONTRADO;
            case RESERVA_NO_VIGENTE -> Motivo.RESERVA_NO_VIGENTE;
            case ARGUMENTO_INVALIDO -> Motivo.ARGUMENTO_INVALIDO;
            case ASIENTO_NO_DISPONIBLE, TRANSICION_INVALIDA -> Motivo.TRANSICION_INVALIDA;
        };
    }
}
