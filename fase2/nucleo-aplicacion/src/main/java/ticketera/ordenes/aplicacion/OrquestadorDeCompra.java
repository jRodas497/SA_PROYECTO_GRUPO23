package ticketera.ordenes.aplicacion;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.Confirmacion;
import ticketera.ordenes.aplicacion.puertos.ResultadoSinConfirmar;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;

/**
 * Orquestador de la Saga de compra. Vive en Órdenes y es el único que decide el paso siguiente: pide el cobro a
 * Pagos, la venta del asiento a Inventario y el boleto a Notificaciones, cada uno por su puerto en el mismo proceso.
 *
 * <p>Reglas:
 * <ul>
 *   <li>Cada paso queda guardado en el estado de la orden antes de llamar al módulo siguiente, con un cambio
 *       condicionado. Si dos procesos intentan el mismo paso, uno lo gana y el otro relee la orden.</li>
 *   <li>Todas las llamadas a otros módulos son idempotentes, así que repetir un paso después de una caída es seguro.</li>
 *   <li>El boleto se pide solo cuando Inventario respondió CONFIRMADA. Si respondió NO_VIGENTE, el pago se revierte.</li>
 *   <li>El rechazo del pago se guarda antes de liberar el asiento, con la liberación marcada como pendiente hasta que
 *       Inventario la confirme.</li>
 *   <li>Si una llamada falla, la excepción sube: el consumidor no confirma el mensaje y la recuperación retoma la
 *       orden desde el paso guardado. La excepción ResultadoSinConfirmar (otro módulo no dio un resultado) es la
 *       salvedad: alAprobarPago y alRechazarPago la atrapan y devuelven el estado guardado, así el consumidor confirma
 *       el evento y no se detiene con el módulo caído; la recuperación termina el paso.</li>
 * </ul>
 */
public class OrquestadorDeCompra {

    /** PASOS_MAXIMOS corta el ciclo de avanzar; una compra completa usa cuatro pasos */
    private static final int PASOS_MAXIMOS = 10;

    private final RepositorioOrdenes ordenes;
    private final ReservasDeInventario reservas;
    private final CobrosDePagos cobros;
    private final BoletosDeNotificaciones boletos;
    private final Clock reloj;

    public OrquestadorDeCompra(RepositorioOrdenes ordenes, ReservasDeInventario reservas, CobrosDePagos cobros,
            BoletosDeNotificaciones boletos, Clock reloj) {
        this.ordenes = ordenes;
        this.reservas = reservas;
        this.cobros = cobros;
        this.boletos = boletos;
        this.reloj = reloj;
    }

    /** El id de correlación de la petición que creó la orden: las tareas lo reabren para seguir la misma compra. */
    public Optional<String> correlacionDe(UUID ordenId) {
        return ordenes.correlacion(ordenId);
    }

    /** trazaDe devuelve el traceparent de la petición que creó la orden, para que las tareas sigan la misma traza */
    public Optional<String> trazaDe(UUID ordenId) {
        return ordenes.traza(ordenId);
    }

    /** pendientesDeCobro devuelve las órdenes nuevas con la reserva vigente cuyo cobro todavía no se pidió */
    public List<Orden> pendientesDeCobro(int limite) {
        return ordenes.sinCobroSolicitado(reloj.instant(), limite);
    }

    /** Primer paso: pide el cobro. El resultado llega después como PagoAprobado o PagoRechazado. */
    public void solicitarCobro(Orden orden) {
        requerido(orden, "orden");
        if (orden.estado() != EstadoOrden.PENDIENTE_PAGO) {
            return;
        }
        cobros.cobrar(orden);
        ordenes.marcarCobroSolicitado(orden.ordenId(), reloj.instant());
    }

    /**
     * PagoAprobado: si la orden esperaba el pago, sigue con la venta del asiento; si ya había expirado, el pago llegó
     * tarde y se revierte. Devuelve el estado en que queda la orden, o vacío si la orden no existe. Si otro módulo no
     * da un resultado, la orden queda en el paso guardado, se devuelve ese estado y la recuperación termina el paso.
     */
    public Optional<EstadoOrden> alAprobarPago(UUID ordenId) {
        requerido(ordenId, "ordenId");
        for (int intento = 0; intento < PASOS_MAXIMOS; intento++) {
            Optional<Orden> orden = ordenes.buscar(ordenId);
            if (orden.isEmpty()) {
                return Optional.empty();
            }
            EstadoOrden estado = orden.get().estado();
            boolean movida = switch (estado) {
                case PENDIENTE_PAGO -> mover(ordenId, estado, EstadoOrden.PAGO_APROBADO, "PAGO_APROBADO");
                case EXPIRADA -> mover(ordenId, estado, EstadoOrden.COMPENSANDO, "PAGO_TARDIO");
                default -> true;
            };
            if (movida) {
                return avanzarSinRetener(ordenId);
            }
        }
        return ordenes.buscar(ordenId).map(Orden::estado);
    }

    /**
     * PagoRechazado: rechaza la orden y después devuelve el asiento. El rechazo se guarda primero, con la liberación
     * marcada como pendiente, así que no depende de que Inventario responda. Si Inventario no da un resultado, se
     * devuelve el estado guardado y la recuperación reintenta la liberación; cualquier otra falla sube. Si no hay
     * nada que arreglar (la reserva no existe o ya no se puede liberar), la bandera queda encendida y la recuperación
     * la abandona y la registra. Si la orden ya expiró, no queda nada que liberar.
     */
    public Optional<EstadoOrden> alRechazarPago(UUID ordenId, String motivo) {
        requerido(ordenId, "ordenId");
        Optional<Orden> orden = ordenes.buscar(ordenId);
        if (orden.isEmpty()) {
            return Optional.empty();
        }
        if (orden.get().estado() == EstadoOrden.PENDIENTE_PAGO
                && mover(ordenId, EstadoOrden.PENDIENTE_PAGO, EstadoOrden.RECHAZADA, "PAGO_RECHAZADO:" + motivo)) {
            try {
                liberarYApagar(orden.get());
            } catch (ResultadoSinConfirmar sinRespuesta) {
                return ordenes.buscar(ordenId).map(Orden::estado);
            } catch (ErrorOrdenes sinArreglo) {
                if (!esSinArreglo(sinArreglo)) {
                    throw sinArreglo;
                }
            }
        }
        return ordenes.buscar(ordenId).map(Orden::estado);
    }

    /** ReservaExpirada: la orden que seguía esperando el pago expira. En cualquier otro paso, la Saga ya decidió. */
    public Optional<EstadoOrden> alExpirarReserva(UUID reservaId) {
        requerido(reservaId, "reservaId");
        Optional<Orden> orden = ordenes.buscarPorReserva(reservaId);
        if (orden.isEmpty()) {
            return Optional.empty();
        }
        if (orden.get().estado() == EstadoOrden.PENDIENTE_PAGO) {
            mover(orden.get().ordenId(), EstadoOrden.PENDIENTE_PAGO, EstadoOrden.EXPIRADA, "RESERVA_EXPIRADA");
        }
        return ordenes.buscar(orden.get().ordenId()).map(Orden::estado);
    }

    /** ResultadoLiberacion dice cómo terminó el reintento de una liberación pendiente */
    public enum ResultadoLiberacion {
        /** LIBERADA indica que Inventario devolvió el asiento, o ya lo había devuelto, y la bandera quedó apagada */
        LIBERADA,
        /**
         * ABANDONADA indica que Inventario respondió que no hay nada que liberar y que esta llamada apagó la bandera,
         * así que quien la hizo debe registrarlo
         */
        ABANDONADA,
        /**
         * YA_CERRADA indica que Inventario respondió que no hay nada que liberar pero otro proceso ya había apagado
         * la bandera, así que no hay nada que registrar
         */
        YA_CERRADA
    }

    /**
     * conLiberacionPendiente devuelve las órdenes rechazadas cuya liberación del asiento sigue pendiente y no cambian
     * desde hace {@code sinCambios}
     */
    public List<Orden> conLiberacionPendiente(Duration sinCambios, int limite) {
        return ordenes.conLiberacionPendiente(reloj.instant().minus(sinCambios), limite);
    }

    /**
     * reintentarLiberacion pide a Inventario devolver el asiento de una orden rechazada y apaga la bandera; si la
     * reserva no existe o no se puede liberar, devuelve ABANDONADA solo cuando esta llamada apagó la bandera (si otro
     * proceso ya la había apagado devuelve YA_CERRADA), y si Inventario no responde deja subir la excepción con la
     * bandera encendida
     */
    public ResultadoLiberacion reintentarLiberacion(Orden orden) {
        requerido(orden, "orden");
        try {
            liberarYApagar(orden);
            return ResultadoLiberacion.LIBERADA;
        } catch (ErrorOrdenes sinArreglo) {
            if (!esSinArreglo(sinArreglo)) {
                throw sinArreglo;
            }
            boolean cerradaAqui = ordenes.terminarLiberacion(orden.ordenId(), reloj.instant());
            return cerradaAqui ? ResultadoLiberacion.ABANDONADA : ResultadoLiberacion.YA_CERRADA;
        }
    }

    /** pagosDisponibles indica si Pagos puede atender una llamada ahora, según el puerto de cobros */
    public boolean pagosDisponibles() {
        return cobros.disponible();
    }

    /** inventarioDisponible indica si Inventario puede atender una llamada ahora, según el puerto de reservas */
    public boolean inventarioDisponible() {
        return reservas.disponible();
    }

    /**
     * detenidas devuelve las órdenes en un paso intermedio que no cambian desde hace {@code sinCambios}, las que dejó
     * a medias una caída, pero solo las que se pueden avanzar con los módulos disponibles: PAGO_APROBADO y
     * CONFIRMANDO_ASIENTO necesitan Inventario, PENDIENTE_BOLETO no necesita ninguno y COMPENSANDO necesita Pagos e
     * Inventario
     */
    public List<Orden> detenidas(Duration sinCambios, int limite) {
        return ordenes.detenidas(reloj.instant().minus(sinCambios), limite,
                atendibles(pagosDisponibles(), inventarioDisponible()));
    }

    /** atendibles devuelve los estados intermedios que se pueden avanzar con los módulos que están disponibles */
    private static Set<EstadoOrden> atendibles(boolean pagos, boolean inventario) {
        Set<EstadoOrden> estados = EnumSet.noneOf(EstadoOrden.class);
        estados.add(EstadoOrden.PENDIENTE_BOLETO);
        if (inventario) {
            estados.add(EstadoOrden.PAGO_APROBADO);
            estados.add(EstadoOrden.CONFIRMANDO_ASIENTO);
            if (pagos) {
                estados.add(EstadoOrden.COMPENSANDO);
            }
        }
        return estados;
    }

    /**
     * Ejecuta los pasos que faltan desde el estado guardado hasta llegar a un estado final o a PENDIENTE_PAGO, que
     * espera un evento. Lo usan los consumidores y la recuperación.
     */
    public Optional<EstadoOrden> avanzar(UUID ordenId) {
        requerido(ordenId, "ordenId");
        for (int paso = 0; paso < PASOS_MAXIMOS; paso++) {
            Optional<Orden> encontrada = ordenes.buscar(ordenId);
            if (encontrada.isEmpty()) {
                return Optional.empty();
            }
            Orden orden = encontrada.get();
            switch (orden.estado()) {
                case PAGO_APROBADO ->
                        mover(ordenId, EstadoOrden.PAGO_APROBADO, EstadoOrden.CONFIRMANDO_ASIENTO, "CONFIRMAR_ASIENTO");
                case CONFIRMANDO_ASIENTO -> confirmarAsiento(orden);
                case PENDIENTE_BOLETO -> ordenes.completar(ordenId, boletos.emitir(orden), reloj.instant());
                case COMPENSANDO -> compensar(orden);
                case PENDIENTE_PAGO, COMPLETADA, RECHAZADA, EXPIRADA, COMPENSADA -> {
                    return Optional.of(orden.estado());
                }
            }
        }
        return ordenes.buscar(ordenId).map(Orden::estado);
    }

    /**
     * avanzarSinRetener ejecuta los pasos que faltan y, si otro módulo no da un resultado, devuelve el estado guardado
     * en lugar de lanzar la excepción, para que el consumidor confirme el evento y la recuperación termine el paso
     */
    private Optional<EstadoOrden> avanzarSinRetener(UUID ordenId) {
        try {
            return avanzar(ordenId);
        } catch (ResultadoSinConfirmar sinRespuesta) {
            return ordenes.buscar(ordenId).map(Orden::estado);
        }
    }

    /** El asiento se vende solo si la reserva sigue vigente; si no, el pago aprobado se compensa. */
    private void confirmarAsiento(Orden orden) {
        Confirmacion respuesta = reservas.confirmar(orden.reservaId(), orden.ordenId());
        if (respuesta == Confirmacion.CONFIRMADA) {
            mover(orden.ordenId(), EstadoOrden.CONFIRMANDO_ASIENTO, EstadoOrden.PENDIENTE_BOLETO, "ASIENTO_VENDIDO");
        } else {
            mover(orden.ordenId(), EstadoOrden.CONFIRMANDO_ASIENTO, EstadoOrden.COMPENSANDO, "RESERVA_NO_VIGENTE");
        }
    }

    /** Devuelve el dinero y, si la reserva seguía activa, el asiento. Las dos llamadas se pueden repetir. */
    private void compensar(Orden orden) {
        cobros.revertir(orden.ordenId());
        reservas.liberar(orden.reservaId());
        mover(orden.ordenId(), EstadoOrden.COMPENSANDO, EstadoOrden.COMPENSADA, "PAGO_REVERTIDO");
    }

    /**
     * liberarYApagar devuelve el asiento a Inventario y apaga la bandera de la liberación pendiente; la llamada a
     * Inventario se puede repetir
     */
    private void liberarYApagar(Orden orden) {
        reservas.liberar(orden.reservaId());
        ordenes.terminarLiberacion(orden.ordenId(), reloj.instant());
    }

    /**
     * esSinArreglo indica si el error es de los que reintentar no arregla, porque la reserva no existe o ya no se
     * puede liberar
     */
    private static boolean esSinArreglo(ErrorOrdenes error) {
        return error.motivo() == Motivo.NO_ENCONTRADO || error.motivo() == Motivo.TRANSICION_INVALIDA;
    }

    /** mover valida el paso en el dominio y lo guarda solo si la orden sigue en {@code desde} */
    private boolean mover(UUID ordenId, EstadoOrden desde, EstadoOrden hacia, String motivo) {
        desde.validarPasoA(hacia);
        return ordenes.transicionar(ordenId, desde, hacia, motivo, reloj.instant());
    }
}
