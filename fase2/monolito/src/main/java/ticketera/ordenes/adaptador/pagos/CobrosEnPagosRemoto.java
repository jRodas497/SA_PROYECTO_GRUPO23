package ticketera.ordenes.adaptador.pagos;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ticketera.ordenes.aplicacion.puertos.CobrosDePagos;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacionCliente;
import ticketera.v1.CobrarOrdenRequest;
import ticketera.v1.ConsultarPagoRequest;
import ticketera.v1.ConsultarPagoResponse;
import ticketera.v1.Dinero;
import ticketera.v1.EstadoPago;
import ticketera.v1.Pago;
import ticketera.v1.PagosServiceGrpc;
import ticketera.v1.PagosServiceGrpc.PagosServiceBlockingStub;
import ticketera.v1.RevertirPagoRequest;
import ticketera.v1.RevertirPagoResponse;

/**
 * CobrosEnPagosRemoto implementa el puerto de cobros de Órdenes contra el servicio de Pagos. Un cobro o una reversión
 * sin respuesta no dicen si ocurrieron, así que antes de decidir consulta el pago de la orden:
 *
 * <ul>
 *   <li>Cobrar: si la consulta encuentra el pago, el cobro se da por pedido y no se repite; si no lo encuentra o la
 *       consulta tampoco responde, lanza PagosSinRespuesta y la pasada siguiente de la tarea repite el cobro, que es
 *       idempotente por orden. Un cobro saturado no se consulta porque Pagos lo rechazó antes de tocar la base.</li>
 *   <li>Revertir: si la consulta dice REVERTIDO, sigue con la liberación; con otro estado o sin consulta, lanza
 *       PagosSinRespuesta y la recuperación repite. Que no haya un pago aprobado lanza ReversionSinPago.</li>
 * </ul>
 *
 * <p>Ningún resultado sin respuesta rechaza la orden: el rechazo solo llega como evento PagoRechazado. El adaptador no
 * reintenta por su cuenta.
 */
public class CobrosEnPagosRemoto implements CobrosDePagos {

    /** LOG registra los cobros con otros datos y las compensaciones sin pago, que no se arreglan reintentando */
    private static final Logger LOG = LoggerFactory.getLogger(CobrosEnPagosRemoto.class);

    /** ORDENES_RECORDADAS es cuántas órdenes sin pago aprobado recuerda para registrarlas una sola vez */
    private static final int ORDENES_RECORDADAS = 1_000;

    /** Plazos reúne el tiempo máximo de cada operación */
    public record Plazos(Duration cobrar, Duration revertir, Duration consultar) {

        /** Plazos rechaza los plazos ausentes o que no son positivos */
        public Plazos {
            exigir(cobrar, "cobrar");
            exigir(revertir, "revertir");
            exigir(consultar, "consultar");
        }

        /** exigir falla con el nombre del plazo que no es válido */
        private static void exigir(Duration plazo, String nombre) {
            if (plazo == null || !plazo.isPositive()) {
                throw new IllegalArgumentException("El plazo de Pagos " + nombre + " tiene que ser positivo");
            }
        }
    }

    private final PagosServiceBlockingStub stub;
    private final Plazos plazos;
    private final Set<UUID> sinPagoRegistradas = Collections.newSetFromMap(Collections.synchronizedMap(
            new LinkedHashMap<UUID, Boolean>() {
                /** removeEldestEntry descarta la orden más antigua cuando se pasa del límite */
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<UUID, Boolean> masAntigua) {
                    return size() > ORDENES_RECORDADAS;
                }
            }));

    /** CobrosEnPagosRemoto recibe el canal hacia Pagos y los plazos de cada operación */
    public CobrosEnPagosRemoto(Channel canal, Plazos plazos) {
        this.stub = PagosServiceGrpc.newBlockingStub(canal).withInterceptors(new InterceptorDeCorrelacionCliente());
        this.plazos = plazos;
    }

    /** cobrar pide a Pagos el cobro de la orden; sin respuesta consulta el pago antes de decidir */
    @Override
    public void cobrar(Orden orden) {
        requerido(orden, "orden");
        CobrarOrdenRequest peticion = CobrarOrdenRequest.newBuilder()
                .setOrdenId(orden.ordenId().toString())
                .setReservaId(orden.reservaId().toString())
                .setMonto(Dinero.newBuilder().setMoneda(orden.total().moneda()).setCentavos(orden.total().centavos()))
                .build();
        try {
            llamar(plazos.cobrar(), conPlazo -> conPlazo.cobrarOrden(peticion));
        } catch (StatusRuntimeException falla) {
            resolverCobro(orden.ordenId(), falla);
        }
    }

    /** revertir pide a Pagos compensar el pago de la orden; sin respuesta consulta el pago antes de decidir */
    @Override
    public void revertir(UUID ordenId) {
        RevertirPagoRequest peticion = RevertirPagoRequest.newBuilder()
                .setOrdenId(requerido(ordenId, "ordenId").toString())
                .build();
        RevertirPagoResponse respuesta;
        try {
            respuesta = llamar(plazos.revertir(), conPlazo -> conPlazo.revertirPago(peticion));
        } catch (StatusRuntimeException falla) {
            resolverReversion(ordenId, falla);
            return;
        }
        switch (respuesta.getResultado()) {
            case RESULTADO_REVERSION_REVERTIDO -> {
            }
            case RESULTADO_REVERSION_SIN_PAGO_APROBADO -> {
                registrarSinPagoUnaVez(ordenId);
                throw new ReversionSinPago(ordenId);
            }
            case RESULTADO_REVERSION_NO_ESPECIFICADO, UNRECOGNIZED ->
                    throw new IllegalStateException("Pagos respondió RevertirPago sin un resultado conocido");
        }
    }

    /** resolverCobro decide qué hace el cobro con la falla: consultar, no dar nada por hecho, registrar o fallar */
    private void resolverCobro(UUID ordenId, StatusRuntimeException falla) {
        Status.Code codigo = falla.getStatus().getCode();
        switch (codigo) {
            case RESOURCE_EXHAUSTED -> throw new PagosSinRespuesta("CobrarOrden", codigo, falla);
            case UNAVAILABLE, DEADLINE_EXCEEDED, CANCELLED, INTERNAL, UNKNOWN -> {
                if (consultar(ordenId).isEmpty()) {
                    throw new PagosSinRespuesta("CobrarOrden", codigo, falla);
                }
            }
            default -> {
                if (codigo == Status.Code.FAILED_PRECONDITION && "COBRO_DISTINTO".equals(ErroresGrpc.razon(falla))) {
                    LOG.atError().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "CobrarOrden")
                            .addKeyValue("ordenId", ordenId).addKeyValue("resultado", "COBRO_DISTINTO")
                            .log("Pagos ya tiene un cobro de la orden con otros datos; no se reintenta");
                    return;
                }
                throw new IllegalStateException("Pagos falló en CobrarOrden: " + codigo, falla);
            }
        }
    }

    /** resolverReversion decide qué hace la reversión con la falla: consultar, no dar nada por hecho o fallar */
    private void resolverReversion(UUID ordenId, StatusRuntimeException falla) {
        Status.Code codigo = falla.getStatus().getCode();
        switch (codigo) {
            case RESOURCE_EXHAUSTED -> throw new PagosSinRespuesta("RevertirPago", codigo, falla);
            case UNAVAILABLE, DEADLINE_EXCEEDED, CANCELLED, INTERNAL, UNKNOWN -> {
                boolean yaRevertido = consultar(ordenId)
                        .map(pago -> pago.getEstado() == EstadoPago.ESTADO_PAGO_REVERTIDO)
                        .orElse(false);
                if (!yaRevertido) {
                    throw new PagosSinRespuesta("RevertirPago", codigo, falla);
                }
            }
            default -> throw new IllegalStateException("Pagos falló en RevertirPago: " + codigo, falla);
        }
    }

    /** consultar pide el pago de la orden; vacío si no lo tiene o si la consulta tampoco da una respuesta */
    private Optional<Pago> consultar(UUID ordenId) {
        ConsultarPagoRequest peticion = ConsultarPagoRequest.newBuilder().setOrdenId(ordenId.toString()).build();
        try {
            return Optional.of(llamar(plazos.consultar(), conPlazo -> conPlazo.consultarPago(peticion)))
                    .filter(ConsultarPagoResponse::hasPago)
                    .map(ConsultarPagoResponse::getPago);
        } catch (StatusRuntimeException sinConsulta) {
            return Optional.empty();
        }
    }

    /** registrarSinPagoUnaVez registra como ERROR la orden sin pago aprobado la primera vez que se ve */
    private void registrarSinPagoUnaVez(UUID ordenId) {
        if (sinPagoRegistradas.add(ordenId)) {
            LOG.atError().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "RevertirPago")
                    .addKeyValue("ordenId", ordenId).addKeyValue("resultado", "SIN_PAGO_APROBADO")
                    .log("Pagos no tiene un pago aprobado que revertir; la orden queda en COMPENSANDO");
        }
    }

    /** llamar ejecuta una llamada con su plazo */
    private <T> T llamar(Duration plazo, Function<PagosServiceBlockingStub, T> llamada) {
        return llamada.apply(stub.withDeadlineAfter(plazo.toNanos(), TimeUnit.NANOSECONDS));
    }
}
