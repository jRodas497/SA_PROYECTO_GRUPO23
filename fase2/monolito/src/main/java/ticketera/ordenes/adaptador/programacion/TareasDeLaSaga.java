package ticketera.ordenes.adaptador.programacion;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import ticketera.ordenes.adaptador.inventario.InventarioSinRespuesta;
import ticketera.ordenes.adaptador.pagos.PagosSinRespuesta;
import ticketera.ordenes.aplicacion.OrquestadorDeCompra;
import ticketera.ordenes.dominio.EstadoOrden;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.TrazasW3C;

/**
 * TareasDeLaSaga mueve lo que no llega por un evento:
 *
 * <ul>
 *   <li>pedirCobros, cada segundo: pide a Pagos el cobro de las órdenes nuevas.</li>
 *   <li>retomarDetenidas, cada 15 s: retoma las órdenes que quedaron en un paso intermedio, por ejemplo porque el
 *       monolito se reinició a la mitad o porque Inventario o Notificaciones fallaron, y reintenta la liberación del
 *       asiento de las órdenes rechazadas cuando Inventario no la confirmó.</li>
 * </ul>
 *
 * <p>Cada orden se trabaja con el id de correlación y dentro de la traza de la petición CrearOrden, y la falla de una no
 * detiene a las demás.
 */
public class TareasDeLaSaga {

    /** LOTE es cuántas órdenes atiende cada pasada como máximo */
    private static final int LOTE = 50;

    /** LOG registra cada cobro pedido, cada orden retomada y las fallas */
    private static final Logger LOG = LoggerFactory.getLogger(TareasDeLaSaga.class);

    /** INSTRUMENTACION es el nombre del tracer de las tareas de la Saga */
    static final String INSTRUMENTACION = "ticketera.ordenes.tareas";

    private final OrquestadorDeCompra saga;
    private final Duration detenidaTras;
    private final Tracer tracer;

    /**
     * @param detenidaTras cuánto tiempo sin cambios hace falta para considerar detenida una orden; menos que eso puede
     *     ser un consumidor que la está trabajando
     */
    public TareasDeLaSaga(OrquestadorDeCompra saga, Duration detenidaTras) {
        this(saga, detenidaTras, OpenTelemetry.noop());
    }

    /** TareasDeLaSaga abre con este SDK un span por cada orden trabajada, hijo de la traza que creó la orden */
    public TareasDeLaSaga(OrquestadorDeCompra saga, Duration detenidaTras, OpenTelemetry openTelemetry) {
        this.saga = saga;
        this.detenidaTras = detenidaTras;
        this.tracer = openTelemetry.getTracer(INSTRUMENTACION);
    }

    /**
     * pedirCobros pide el cobro de cada orden nueva; el resultado llega después por pago-aprobado o pago-rechazado.
     * Con Pagos no disponible no consulta las órdenes, y si deja de estarlo a mitad de la pasada corta ahí; que Pagos
     * no responda por una orden no detiene a las demás
     */
    @Scheduled(initialDelayString = "${ticketera.ordenes.saga.intervalo-cobros:PT1S}",
            fixedDelayString = "${ticketera.ordenes.saga.intervalo-cobros:PT1S}")
    public void pedirCobros() {
        if (!saga.pagosDisponibles()) {
            LOG.atDebug().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "pedirCobros")
                    .log("Pagos no está disponible; la pasada de cobros se omite");
            return;
        }
        List<Orden> pendientes = leer("pedirCobros", () -> saga.pendientesDeCobro(LOTE));
        for (int i = 0; i < pendientes.size(); i++) {
            if (!saga.pagosDisponibles()) {
                LOG.atDebug().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "pedirCobros")
                        .addKeyValue("omitidas", pendientes.size() - i)
                        .log("Pagos dejó de estar disponible; la pasada de cobros se corta");
                return;
            }
            Orden orden = pendientes.get(i);
            conCorrelacion(orden, "pedirCobros", () -> {
                saga.solicitarCobro(orden);
                return "COBRO_PEDIDO";
            });
        }
    }

    /**
     * retomarDetenidas avanza cada orden detenida desde el paso que tiene guardado y reintenta las liberaciones
     * pendientes; una liberación que no tiene arreglo se registra como ERROR una sola vez, porque se abandona. Solo
     * toma las órdenes que se pueden avanzar con los módulos disponibles y no reintenta liberaciones con Inventario no
     * disponible, y lo deja anotado una sola vez por pasada
     */
    @Scheduled(initialDelayString = "${ticketera.ordenes.saga.intervalo-recuperacion:PT15S}",
            fixedDelayString = "${ticketera.ordenes.saga.intervalo-recuperacion:PT15S}")
    public void retomarDetenidas() {
        boolean pagos = saga.pagosDisponibles();
        boolean inventario = saga.inventarioDisponible();
        if (!pagos || !inventario) {
            LOG.atDebug().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "retomarDetenidas")
                    .addKeyValue("pagosDisponible", pagos).addKeyValue("inventarioDisponible", inventario)
                    .log("Hay un módulo no disponible; la pasada de recuperación atiende solo lo que no lo necesita");
        }
        for (Orden orden : leer("retomarDetenidas", () -> saga.detenidas(detenidaTras, LOTE))) {
            conCorrelacion(orden, "retomarDetenidas",
                    () -> saga.avanzar(orden.ordenId()).map(EstadoOrden::name).orElse("SIN_ORDEN"));
        }
        if (!inventario) {
            return;
        }
        for (Orden orden : leer("liberarPendientes", () -> saga.conLiberacionPendiente(detenidaTras, LOTE))) {
            conCorrelacion(orden, "liberarPendientes", () -> liberar(orden));
        }
    }

    /** liberar reintenta la liberación del asiento y, si no tiene arreglo, la registra como ERROR antes de seguir */
    private String liberar(Orden orden) {
        OrquestadorDeCompra.ResultadoLiberacion resultado = saga.reintentarLiberacion(orden);
        if (resultado == OrquestadorDeCompra.ResultadoLiberacion.ABANDONADA) {
            LOG.atError().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "liberarPendientes")
                    .addKeyValue("ordenId", orden.ordenId()).addKeyValue("resultado", "LIBERACION_ABANDONADA")
                    .log("Inventario no puede liberar el asiento de la orden rechazada; no se reintenta más");
        }
        return resultado.name();
    }

    /** leer consulta las órdenes pendientes; si la base no responde, lo registra y espera a la pasada siguiente */
    private static List<Orden> leer(String operacion, Supplier<List<Orden>> consulta) {
        try {
            return consulta.get();
        } catch (RuntimeException falla) {
            LOG.atError().addKeyValue("modulo", "ordenes").addKeyValue("operacion", operacion)
                    .setCause(falla).log("No se pudieron leer las órdenes de la Saga");
            return List.of();
        }
    }

    /**
     * conCorrelacion trabaja la orden con la correlación y dentro de la traza de su compra, y registra el resultado o
     * la falla; que Pagos o Inventario no respondan no se registra aquí, porque la protección de la llamada ya lo
     * registró, y la pasada siguiente lo reintenta
     */
    private void conCorrelacion(Orden orden, String operacion, Supplier<String> trabajo) {
        Optional<String> correlacion = Optional.empty();
        Optional<String> traza = Optional.empty();
        try {
            correlacion = saga.correlacionDe(orden.ordenId());
            traza = saga.trazaDe(orden.ordenId());
        } catch (RuntimeException sinCorrelacion) {
            // se trabaja con una correlación nueva
        }
        Span span = tracer.spanBuilder(operacion).setSpanKind(SpanKind.INTERNAL)
                .setParent(TrazasW3C.contextoDe(traza.orElse(null)))
                .setAttribute("ticketera.orden.id", orden.ordenId().toString())
                .startSpan();
        try (Scope alcance = span.makeCurrent();
                Correlacion.Ambito ambito = Correlacion.abrir(Correlacion.normalizar(correlacion.orElse(null)))) {
            String resultado = trabajo.get();
            span.setAttribute("ticketera.saga.resultado", resultado);
            LOG.atInfo().addKeyValue("modulo", "ordenes").addKeyValue("operacion", operacion)
                    .addKeyValue("ordenId", orden.ordenId()).addKeyValue("resultado", resultado)
                    .log("Paso de la Saga desde una tarea");
        } catch (PagosSinRespuesta | InventarioSinRespuesta sinRespuesta) {
            span.setStatus(StatusCode.ERROR, "sin respuesta; la pasada siguiente lo reintenta");
        } catch (RuntimeException falla) {
            span.setStatus(StatusCode.ERROR, "la pasada siguiente lo reintenta");
            span.recordException(falla);
            LOG.atError().addKeyValue("modulo", "ordenes").addKeyValue("operacion", operacion)
                    .addKeyValue("ordenId", orden.ordenId()).addKeyValue("resultado", "REINTENTO")
                    .setCause(falla).log("Falló un paso de la Saga; la pasada siguiente lo reintenta");
        } finally {
            span.end();
        }
    }
}
