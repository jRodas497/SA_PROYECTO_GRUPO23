package ticketera.ordenes.adaptador.inventario;

import static ticketera.ordenes.dominio.ErrorOrdenes.requerido;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Timestamp;
import com.google.rpc.ErrorInfo;
import io.grpc.Channel;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacionCliente;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioInternoServiceGrpc.InventarioInternoServiceBlockingStub;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.ObtenerReservaVigenteRequest;
import ticketera.v1.ObtenerReservaVigenteResponse;

/** ReservasEnInventarioRemoto implementa el puerto de Órdenes contra el puerto interno del servicio de Inventario */
public class ReservasEnInventarioRemoto implements ReservasDeInventario {

    /** Plazos reúne el tiempo máximo de cada operación */
    public record Plazos(Duration confirmar, Duration liberar, Duration obtenerVigente) {

        /** Plazos rechaza los plazos ausentes o que no son positivos */
        public Plazos {
            exigir(confirmar, "confirmar");
            exigir(liberar, "liberar");
            exigir(obtenerVigente, "obtener-vigente");
        }

        /** exigir falla con el nombre del plazo que no es válido */
        private static void exigir(Duration plazo, String nombre) {
            if (plazo == null || !plazo.isPositive()) {
                throw new IllegalArgumentException("El plazo de Inventario " + nombre + " tiene que ser positivo");
            }
        }
    }

    private final InventarioInternoServiceBlockingStub stub;
    private final Plazos plazos;

    /** ReservasEnInventarioRemoto recibe el canal hacia Inventario y los plazos de cada operación */
    public ReservasEnInventarioRemoto(Channel canal, Plazos plazos) {
        this.stub = InventarioInternoServiceGrpc.newBlockingStub(canal)
                .withInterceptors(new InterceptorDeCorrelacionCliente());
        this.plazos = plazos;
    }

    /** obtenerVigente pide a Inventario la reserva vigente del comprador */
    @Override
    public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
        ObtenerReservaVigenteRequest peticion = ObtenerReservaVigenteRequest.newBuilder()
                .setReservaId(requerido(reservaId, "reservaId").toString())
                .setCompradorId(requerido(compradorId, "compradorId"))
                .build();
        ObtenerReservaVigenteResponse respuesta = llamar("ObtenerReservaVigente", plazos.obtenerVigente(),
                conPlazo -> conPlazo.obtenerReservaVigente(peticion));
        if (!respuesta.hasExpiresAt()) {
            throw new IllegalStateException("Inventario respondió ObtenerReservaVigente sin expires_at");
        }
        return new ReservaVigente(UUID.fromString(respuesta.getReservaId()), respuesta.getEventoId(),
                respuesta.getAsientoId(), respuesta.getZonaId(), instante(respuesta.getExpiresAt()));
    }

    /** confirmar pide a Inventario que venda el asiento a la orden */
    @Override
    public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
        ConfirmarReservaRequest peticion = ConfirmarReservaRequest.newBuilder()
                .setReservaId(requerido(reservaId, "reservaId").toString())
                .setOrdenId(requerido(ordenId, "ordenId").toString())
                .build();
        return switch (llamar("ConfirmarReserva", plazos.confirmar(),
                conPlazo -> conPlazo.confirmarReserva(peticion)).getResultado()) {
            case RESULTADO_CONFIRMACION_CONFIRMADA -> Confirmacion.CONFIRMADA;
            case RESULTADO_CONFIRMACION_NO_VIGENTE -> Confirmacion.NO_VIGENTE;
            case RESULTADO_CONFIRMACION_NO_ESPECIFICADO, UNRECOGNIZED ->
                    throw new IllegalStateException("Inventario respondió ConfirmarReserva sin un resultado conocido");
        };
    }

    /** liberar pide a Inventario que devuelva el asiento; que ya estuviera libre también es un final correcto */
    @Override
    public void liberar(UUID reservaId) {
        LiberarReservaRequest peticion = LiberarReservaRequest.newBuilder()
                .setReservaId(requerido(reservaId, "reservaId").toString())
                .build();
        switch (llamar("LiberarReserva", plazos.liberar(),
                conPlazo -> conPlazo.liberarReserva(peticion)).getResultado()) {
            case RESULTADO_LIBERACION_LIBERADA, RESULTADO_LIBERACION_YA_LIBRE -> {
            }
            case RESULTADO_LIBERACION_NO_ESPECIFICADO, UNRECOGNIZED ->
                    throw new IllegalStateException("Inventario respondió LiberarReserva sin un resultado conocido");
        }
    }

    /** llamar ejecuta una llamada con su plazo y traduce el error gRPC, que nunca sale de este adaptador */
    private <T> T llamar(String operacion, Duration plazo,
            Function<InventarioInternoServiceBlockingStub, T> llamada) {
        try {
            return llamada.apply(stub.withDeadlineAfter(plazo.toNanos(), TimeUnit.NANOSECONDS));
        } catch (StatusRuntimeException falla) {
            throw traducir(operacion, falla);
        }
    }

    /** traducir distingue el rechazo confirmado por su código y razón, la falta de respuesta y la falla inesperada */
    private static RuntimeException traducir(String operacion, StatusRuntimeException falla) {
        io.grpc.Status estado = falla.getStatus();
        String mensaje = estado.getDescription();
        return switch (estado.getCode()) {
            case UNAVAILABLE, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, CANCELLED ->
                    new InventarioSinRespuesta(operacion, estado.getCode(), falla);
            default -> switch (estado.getCode().name() + " " + razon(falla)) {
                case "INVALID_ARGUMENT ARGUMENTO_INVALIDO" -> new ErrorOrdenes(Motivo.ARGUMENTO_INVALIDO, mensaje);
                case "NOT_FOUND NO_ENCONTRADO" -> new ErrorOrdenes(Motivo.NO_ENCONTRADO, mensaje);
                case "FAILED_PRECONDITION RESERVA_NO_VIGENTE" ->
                        new ErrorOrdenes(Motivo.RESERVA_NO_VIGENTE, mensaje);
                case "INTERNAL TRANSICION_INVALIDA" -> new ErrorOrdenes(Motivo.TRANSICION_INVALIDA, mensaje);
                default -> new IllegalStateException(
                        "Inventario falló en " + operacion + ": " + estado.getCode(), falla);
            };
        };
    }

    /** razon devuelve el reason del ErrorInfo de la plataforma, o vacío si el error no lo trae */
    private static String razon(StatusRuntimeException falla) {
        for (Any detalle : StatusProto.fromThrowable(falla).getDetailsList()) {
            if (detalle.is(ErrorInfo.class)) {
                try {
                    ErrorInfo info = detalle.unpack(ErrorInfo.class);
                    if (ErroresGrpc.DOMINIO.equals(info.getDomain())) {
                        return info.getReason();
                    }
                } catch (InvalidProtocolBufferException ilegible) {
                    return "";
                }
            }
        }
        return "";
    }

    /** instante convierte la marca de tiempo del contrato */
    private static Instant instante(Timestamp marca) {
        return Instant.ofEpochSecond(marca.getSeconds(), marca.getNanos());
    }
}
