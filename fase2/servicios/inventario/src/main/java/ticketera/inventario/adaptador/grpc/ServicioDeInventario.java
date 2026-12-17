package ticketera.inventario.adaptador.grpc;

import com.google.protobuf.Timestamp;
import com.google.rpc.Code;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.Reserva;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.grpc.FallasDeBaseDeDatos;
import ticketera.plataforma.seguridad.ContextoDeSeguridad;
import ticketera.plataforma.seguridad.PrincipalAutenticado;
import ticketera.v1.Asiento;
import ticketera.v1.EstadoAsiento;
import ticketera.v1.EstadoReserva;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;
import ticketera.v1.ReservarAsientoRequest;
import ticketera.v1.ReservarAsientoResponse;

/** ServicioDeInventario atiende las llamadas gRPC de Inventario con sus casos de uso y traduce sus errores al contrato */
public class ServicioDeInventario extends InventarioServiceGrpc.InventarioServiceImplBase {

    /** LOG registra las fallas inesperadas con su causa, que nunca viaja al cliente, y en DEBUG el pool agotado */
    private static final Logger LOG = LoggerFactory.getLogger(ServicioDeInventario.class);

    private final ConsultarDisponibilidad consultarDisponibilidad;
    private final ReservarAsiento reservarAsiento;

    /** ServicioDeInventario recibe los casos de uso de consulta y de reserva */
    public ServicioDeInventario(ConsultarDisponibilidad consultarDisponibilidad, ReservarAsiento reservarAsiento) {
        this.consultarDisponibilidad = consultarDisponibilidad;
        this.reservarAsiento = reservarAsiento;
    }

    /** obtenerDisponibilidad responde todos los asientos del evento con su estado; un evento sin asientos da una lista vacía */
    @Override
    public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
            StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
        responder("ObtenerDisponibilidad", respuesta, () -> ObtenerDisponibilidadResponse.newBuilder()
                .addAllAsientos(consultarDisponibilidad.asientos(peticion.getEventoId()).stream()
                        .map(ServicioDeInventario::asiento)
                        .toList())
                .build());
    }

    /** reservarAsiento reserva el asiento a nombre del sub del token; el mismo request_id devuelve la misma reserva */
    @Override
    public void reservarAsiento(ReservarAsientoRequest peticion, StreamObserver<ReservarAsientoResponse> respuesta) {
        responder("ReservarAsiento", respuesta, () -> {
            String compradorId = ContextoDeSeguridad.principalActual()
                    .map(PrincipalAutenticado::sub)
                    .orElseThrow(ErroresGrpc::tokenInvalido);
            Reserva reserva = reservarAsiento.ejecutar(new ReservarAsiento.Solicitud(
                    compradorId, peticion.getEventoId(), peticion.getAsientoId(), peticion.getRequestId()));
            return ReservarAsientoResponse.newBuilder()
                    .setReservaId(reserva.reservaId().toString())
                    .setExpiresAt(marca(reserva.expiresAt()))
                    .setEstado(estado(reserva.estado()))
                    .build();
        });
    }

    /** responder ejecuta el caso de uso y envía su resultado, o el error del contrato que corresponde a la falla */
    static <T> void responder(String metodo, StreamObserver<T> respuesta, Supplier<T> caso) {
        T resultado;
        try {
            resultado = caso.get();
        } catch (ErrorInventario negocio) {
            respuesta.onError(traducir(metodo, negocio));
            return;
        } catch (StatusRuntimeException contrato) {
            respuesta.onError(contrato);
            return;
        } catch (RuntimeException inesperada) {
            if (FallasDeBaseDeDatos.esPoolAgotado(inesperada)) {
                LOG.debug("{} rechazada porque el pool de conexiones está agotado", metodo);
            } else {
                LOG.error("Falló {}", metodo, inesperada);
            }
            respuesta.onError(traducirFallaInesperada(inesperada));
            return;
        }
        respuesta.onNext(resultado);
        respuesta.onCompleted();
    }

    /** traducirFallaInesperada distingue la base caída, el pool sin conexiones libres y cualquier otra falla */
    private static StatusRuntimeException traducirFallaInesperada(RuntimeException inesperada) {
        if (FallasDeBaseDeDatos.esBaseNoDisponible(inesperada)) {
            return ErroresGrpc.baseNoDisponible();
        }
        if (FallasDeBaseDeDatos.esPoolAgotado(inesperada)) {
            return ErroresGrpc.inventarioSaturado();
        }
        return ErroresGrpc.errorInterno();
    }

    /** traducir aplica la tabla de errores de proto/README.md: el reason es el nombre del motivo del dominio */
    private static StatusRuntimeException traducir(String metodo, ErrorInventario error) {
        String razon = error.motivo().name();
        return switch (error.motivo()) {
            case ARGUMENTO_INVALIDO -> ErroresGrpc.crear(Code.INVALID_ARGUMENT, razon, error.getMessage());
            case NO_ENCONTRADO -> ErroresGrpc.crear(Code.NOT_FOUND, razon, error.getMessage());
            case ASIENTO_NO_DISPONIBLE, RESERVA_NO_VIGENTE ->
                    ErroresGrpc.crear(Code.FAILED_PRECONDITION, razon, error.getMessage());
            case TRANSICION_INVALIDA -> {
                LOG.error("Falló {} por una transición que el dominio no permite", metodo, error);
                yield ErroresGrpc.crear(Code.INTERNAL, razon, "Ocurrió un error interno");
            }
        };
    }

    /** asiento convierte un asiento del dominio en el mensaje del contrato */
    private static Asiento asiento(AsientoEvento origen) {
        return Asiento.newBuilder()
                .setAsientoId(origen.asientoId())
                .setZonaId(origen.zonaId())
                .setFila(origen.fila())
                .setNumero(origen.numero())
                .setEstado(switch (origen.estado()) {
                    case DISPONIBLE -> EstadoAsiento.ESTADO_ASIENTO_DISPONIBLE;
                    case RESERVADO -> EstadoAsiento.ESTADO_ASIENTO_RESERVADO;
                    case VENDIDO -> EstadoAsiento.ESTADO_ASIENTO_VENDIDO;
                })
                .build();
    }

    /** estado convierte el estado de una reserva del dominio en el del contrato */
    private static EstadoReserva estado(ticketera.inventario.dominio.EstadoReserva origen) {
        return switch (origen) {
            case ACTIVA -> EstadoReserva.ESTADO_RESERVA_ACTIVA;
            case CONFIRMADA -> EstadoReserva.ESTADO_RESERVA_CONFIRMADA;
            case LIBERADA -> EstadoReserva.ESTADO_RESERVA_LIBERADA;
            case EXPIRADA -> EstadoReserva.ESTADO_RESERVA_EXPIRADA;
        };
    }

    /** marca convierte un instante en la marca de tiempo del contrato */
    static Timestamp marca(Instant instante) {
        return Timestamp.newBuilder()
                .setSeconds(instante.getEpochSecond())
                .setNanos(instante.getNano())
                .build();
    }
}
