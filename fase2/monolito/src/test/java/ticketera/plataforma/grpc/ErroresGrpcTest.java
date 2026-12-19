package ticketera.plataforma.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.protobuf.Any;
import com.google.rpc.Code;
import com.google.rpc.ErrorInfo;
import com.google.rpc.Status;
import io.grpc.protobuf.StatusProto;
import org.junit.jupiter.api.Test;

/** ErroresGrpcTest comprueba cómo se lee la razón de un error de la plataforma */
class ErroresGrpcTest {

    /** razonDevuelveLaDelErrorInfoDeLaPlataforma verifica la razón de un error armado con crear */
    @Test
    void razonDevuelveLaDelErrorInfoDeLaPlataforma() {
        assertEquals("COBRO_DISTINTO",
                ErroresGrpc.razon(ErroresGrpc.crear(Code.FAILED_PRECONDITION, "COBRO_DISTINTO", "detalle")));
    }

    /** razonIgnoraElErrorInfoDeOtroDominio verifica que solo cuenta el dominio de la plataforma */
    @Test
    void razonIgnoraElErrorInfoDeOtroDominio() {
        ErrorInfo ajeno = ErrorInfo.newBuilder().setDomain("otro.dominio").setReason("COBRO_DISTINTO").build();
        Status estado = Status.newBuilder().setCode(Code.FAILED_PRECONDITION_VALUE).setMessage("detalle")
                .addDetails(Any.pack(ajeno)).build();

        assertEquals("", ErroresGrpc.razon(StatusProto.toStatusRuntimeException(estado)));
    }

    /** razonDeUnErrorSinDetalleEsVacia verifica el error que trae solo el código */
    @Test
    void razonDeUnErrorSinDetalleEsVacia() {
        assertEquals("", ErroresGrpc.razon(io.grpc.Status.UNAVAILABLE.asRuntimeException()));
    }
}
