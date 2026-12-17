package ticketera.plataforma.grpc;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.Code;
import com.google.rpc.ErrorInfo;
import com.google.rpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;

/** ErroresGrpc arma las respuestas de error con google.rpc.Status y un detalle ErrorInfo en el trailer estándar */
public final class ErroresGrpc {

    /** DOMINIO es el valor de domain de todos los ErrorInfo de la plataforma */
    public static final String DOMINIO = "ticketera.v1";

    /** TOKEN_INVALIDO es la razón de un token ausente o que no se puede validar */
    public static final String TOKEN_INVALIDO = "TOKEN_INVALIDO";

    /** PERMISO_DENEGADO es la razón de un rol que no puede ejecutar la operación */
    public static final String PERMISO_DENEGADO = "PERMISO_DENEGADO";

    /** ERROR_INTERNO es la razón de una falla inesperada del servidor */
    public static final String ERROR_INTERNO = "ERROR_INTERNO";

    /** MONOLITO_SATURADO es la razón de una llamada rechazada por llegar al límite de llamadas simultáneas */
    public static final String MONOLITO_SATURADO = "MONOLITO_SATURADO";

    /** ErroresGrpc es privado porque la clase solo tiene métodos estáticos */
    private ErroresGrpc() {
    }

    /** crear recibe el código, la razón estable y el mensaje, y devuelve la excepción con su estado y sus trailers */
    public static StatusRuntimeException crear(Code codigo, String razon, String mensaje) {
        ErrorInfo detalle = ErrorInfo.newBuilder()
                .setDomain(DOMINIO)
                .setReason(razon)
                .build();
        return StatusProto.toStatusRuntimeException(Status.newBuilder()
                .setCode(codigo.getNumber())
                .setMessage(mensaje)
                .addDetails(Any.pack(detalle))
                .build());
    }

    /** razon devuelve la razón del ErrorInfo de la plataforma en el error, o vacío si el error no la trae */
    public static String razon(StatusRuntimeException falla) {
        for (Any detalle : StatusProto.fromThrowable(falla).getDetailsList()) {
            if (detalle.is(ErrorInfo.class)) {
                try {
                    ErrorInfo info = detalle.unpack(ErrorInfo.class);
                    if (DOMINIO.equals(info.getDomain())) {
                        return info.getReason();
                    }
                } catch (InvalidProtocolBufferException ilegible) {
                    return "";
                }
            }
        }
        return "";
    }

    /** tokenInvalido devuelve el error UNAUTHENTICATED, igual para cualquier falla del token */
    public static StatusRuntimeException tokenInvalido() {
        return crear(Code.UNAUTHENTICATED, TOKEN_INVALIDO, "El token falta o no es válido");
    }

    /** permisoDenegado devuelve el error PERMISSION_DENIED de un token válido sin el rol necesario */
    public static StatusRuntimeException permisoDenegado() {
        return crear(Code.PERMISSION_DENIED, PERMISO_DENEGADO, "El rol no permite ejecutar esta operación");
    }

    /** errorInterno devuelve el error INTERNAL, sin ningún detalle de la causa */
    public static StatusRuntimeException errorInterno() {
        return crear(Code.INTERNAL, ERROR_INTERNO, "Ocurrió un error interno");
    }

    /** monolitoSaturado devuelve el error RESOURCE_EXHAUSTED de una llamada rechazada antes de llegar al servicio */
    public static StatusRuntimeException monolitoSaturado() {
        return crear(Code.RESOURCE_EXHAUSTED, MONOLITO_SATURADO,
                "El monolito llegó a su límite de llamadas simultáneas");
    }
}
