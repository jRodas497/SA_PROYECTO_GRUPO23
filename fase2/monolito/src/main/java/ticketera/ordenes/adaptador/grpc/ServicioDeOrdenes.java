package ticketera.ordenes.adaptador.grpc;

import com.google.rpc.Code;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ticketera.ordenes.adaptador.inventario.InventarioSinRespuesta;
import ticketera.ordenes.aplicacion.ConsultarOrden;
import ticketera.ordenes.aplicacion.CrearOrden;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.Orden;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.seguridad.ContextoDeSeguridad;
import ticketera.plataforma.seguridad.PrincipalAutenticado;
import ticketera.v1.ConsultarOrdenRequest;
import ticketera.v1.ConsultarOrdenResponse;
import ticketera.v1.CrearOrdenRequest;
import ticketera.v1.CrearOrdenResponse;
import ticketera.v1.Dinero;
import ticketera.v1.EstadoOrden;
import ticketera.v1.OrdenesServiceGrpc;

/** ServicioDeOrdenes atiende las llamadas gRPC de Órdenes con sus casos de uso y traduce sus errores al contrato */
public class ServicioDeOrdenes extends OrdenesServiceGrpc.OrdenesServiceImplBase {

    /** LOG registra las fallas inesperadas con su causa, que nunca viaja al cliente */
    private static final Logger LOG = LoggerFactory.getLogger(ServicioDeOrdenes.class);

    /** INVENTARIO_NO_DISPONIBLE es la razón de UNAVAILABLE cuando Inventario no dio una respuesta que decida la orden */
    static final String INVENTARIO_NO_DISPONIBLE = "INVENTARIO_NO_DISPONIBLE";

    private final CrearOrden crearOrden;
    private final ConsultarOrden consultarOrden;

    /** ServicioDeOrdenes recibe los casos de uso de creación y de consulta */
    public ServicioDeOrdenes(CrearOrden crearOrden, ConsultarOrden consultarOrden) {
        this.crearOrden = crearOrden;
        this.consultarOrden = consultarOrden;
    }

    /** crearOrden crea la orden de una reserva del sub del token; repetirla devuelve la misma orden */
    @Override
    public void crearOrden(CrearOrdenRequest peticion, StreamObserver<CrearOrdenResponse> respuesta) {
        responder("CrearOrden", respuesta, () -> {
            String compradorId = comprador();
            Orden orden = crearOrden.ejecutar(new CrearOrden.Solicitud(
                    uuid(peticion.getReservaId(), "reserva_id"), peticion.getClaveIdempotencia(), compradorId));
            return CrearOrdenResponse.newBuilder().setOrden(orden(orden)).build();
        });
    }

    /**
     * consultarOrden devuelve una orden del sub del token, con el boleto y su código QR si está COMPLETADA; la de otro
     * comprador responde NOT_FOUND. El QR viaja solo en la respuesta, nunca en los registros.
     */
    @Override
    public void consultarOrden(ConsultarOrdenRequest peticion, StreamObserver<ConsultarOrdenResponse> respuesta) {
        responder("ConsultarOrden", respuesta, () -> {
            String compradorId = comprador();
            ConsultarOrden.Consulta consulta = consultarOrden.ejecutar(uuid(peticion.getOrdenId(), "orden_id"),
                    compradorId);
            ticketera.v1.Orden.Builder orden = orden(consulta.orden()).toBuilder();
            consulta.codigoQr().ifPresent(orden::setCodigoQr);
            return ConsultarOrdenResponse.newBuilder().setOrden(orden).build();
        });
    }

    /** comprador es el sub del token que validó el interceptor de seguridad */
    private static String comprador() {
        return ContextoDeSeguridad.principalActual()
                .map(PrincipalAutenticado::sub)
                .orElseThrow(ErroresGrpc::tokenInvalido);
    }

    /** uuid convierte un id de la solicitud; si falta o no es un UUID, es un argumento inválido */
    private static UUID uuid(String valor, String campo) {
        ErrorOrdenes.requerido(valor, campo);
        try {
            return UUID.fromString(valor);
        } catch (IllegalArgumentException formato) {
            throw new ErrorOrdenes(Motivo.ARGUMENTO_INVALIDO, campo + " no es un UUID");
        }
    }

    /** responder ejecuta el caso de uso y envía su resultado, o el error del contrato que corresponde a la falla */
    private static <T> void responder(String metodo, StreamObserver<T> respuesta, Supplier<T> caso) {
        T resultado;
        try {
            resultado = caso.get();
        } catch (ErrorOrdenes negocio) {
            respuesta.onError(traducir(metodo, negocio));
            return;
        } catch (StatusRuntimeException contrato) {
            respuesta.onError(contrato);
            return;
        } catch (InventarioSinRespuesta sinRespuesta) {
            LOG.warn("Falló {} porque Inventario no respondió: {}", metodo, sinRespuesta.codigo());
            respuesta.onError(ErroresGrpc.crear(Code.UNAVAILABLE, INVENTARIO_NO_DISPONIBLE,
                    "Inventario no está disponible, reintente con la misma reserva"));
            return;
        } catch (RuntimeException inesperada) {
            LOG.error("Falló {}", metodo, inesperada);
            respuesta.onError(ErroresGrpc.errorInterno());
            return;
        }
        respuesta.onNext(resultado);
        respuesta.onCompleted();
    }

    /** traducir aplica la tabla de errores de proto/README.md: el reason es el nombre del motivo del dominio */
    private static StatusRuntimeException traducir(String metodo, ErrorOrdenes error) {
        String razon = error.motivo().name();
        return switch (error.motivo()) {
            case ARGUMENTO_INVALIDO -> ErroresGrpc.crear(Code.INVALID_ARGUMENT, razon, error.getMessage());
            case NO_ENCONTRADO -> ErroresGrpc.crear(Code.NOT_FOUND, razon, error.getMessage());
            case RESERVA_NO_VIGENTE -> ErroresGrpc.crear(Code.FAILED_PRECONDITION, razon, error.getMessage());
            case TRANSICION_INVALIDA -> {
                LOG.error("Falló {} por una transición que el dominio no permite", metodo, error);
                yield ErroresGrpc.crear(Code.INTERNAL, razon, "Ocurrió un error interno");
            }
        };
    }

    /** orden convierte una orden del dominio en el mensaje del contrato; el boleto queda vacío hasta emitirse */
    private static ticketera.v1.Orden orden(Orden origen) {
        ticketera.v1.Orden.Builder orden = ticketera.v1.Orden.newBuilder()
                .setOrdenId(origen.ordenId().toString())
                .setReservaId(origen.reservaId().toString())
                .setEventoId(origen.eventoId())
                .setAsientoId(origen.asientoId())
                .setEstado(estado(origen.estado()))
                .setTotal(Dinero.newBuilder()
                        .setMoneda(origen.total().moneda())
                        .setCentavos(origen.total().centavos()));
        if (origen.boletoId() != null) {
            orden.setBoletoId(origen.boletoId());
        }
        return orden.build();
    }

    /** estado muestra los pasos intermedios de la Saga como EN_PROCESO, como define ordenes.proto */
    private static EstadoOrden estado(ticketera.ordenes.dominio.EstadoOrden origen) {
        return switch (origen) {
            case PENDIENTE_PAGO -> EstadoOrden.ESTADO_ORDEN_PENDIENTE_PAGO;
            case PAGO_APROBADO, CONFIRMANDO_ASIENTO, PENDIENTE_BOLETO, COMPENSANDO -> EstadoOrden.ESTADO_ORDEN_EN_PROCESO;
            case COMPLETADA -> EstadoOrden.ESTADO_ORDEN_COMPLETADA;
            case RECHAZADA -> EstadoOrden.ESTADO_ORDEN_RECHAZADA;
            case EXPIRADA -> EstadoOrden.ESTADO_ORDEN_EXPIRADA;
            case COMPENSADA -> EstadoOrden.ESTADO_ORDEN_COMPENSADA;
        };
    }
}
