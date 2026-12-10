package ticketera.plataforma.seguridad;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.exception.GrpcExceptionHandlerInterceptor;
import ticketera.plataforma.grpc.ErroresGrpc;

/** InterceptorDeSeguridad autentica y autoriza cada llamada gRPC antes de que llegue al servicio */
@GlobalServerInterceptor
@Order(InterceptorDeSeguridad.ORDEN)
public class InterceptorDeSeguridad implements ServerInterceptor {

    /** ORDEN lo ubica dentro del interceptor de excepciones y antes de los interceptores de negocio, porque un número menor corre primero */
    public static final int ORDEN = GrpcExceptionHandlerInterceptor.ORDER + 10;

    /** AUTHORIZATION es la clave de metadata en la que viaja el token */
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    /** ESQUEMA es el prefijo que precede al token, aceptado sin distinguir mayúsculas */
    private static final String ESQUEMA = "Bearer ";

    /** LOG registra cada llamada rechazada, nunca con el token */
    private static final Logger LOG = LoggerFactory.getLogger(InterceptorDeSeguridad.class);

    private final ValidadorDeToken validador;

    /** InterceptorDeSeguridad recibe el validador de tokens */
    public InterceptorDeSeguridad(ValidadorDeToken validador) {
        this.validador = validador;
    }

    /** interceptCall deja pasar los métodos públicos, exige un token válido y un rol permitido en los demás, y publica el principal en el contexto */
    @Override
    public <S, R> ServerCall.Listener<S> interceptCall(
            ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
        String metodo = llamada.getMethodDescriptor().getFullMethodName();
        if (MatrizDePermisos.esPublico(metodo)) {
            return siguiente.startCall(llamada, cabeceras);
        }
        PrincipalAutenticado principal;
        try {
            principal = validador.validar(tokenDe(cabeceras));
        } catch (TokenInvalidoException falla) {
            LOG.warn("Llamada sin autenticar a {} [{}]", metodo, falla.categoria());
            return cerrar(llamada, ErroresGrpc.tokenInvalido());
        } catch (Exception inesperada) {
            LOG.error("Llamada sin autenticar a {}: error inesperado del validador {} en {}", metodo,
                    inesperada.getClass().getName(), origenDe(inesperada));
            return cerrar(llamada, ErroresGrpc.tokenInvalido());
        }
        if (!MatrizDePermisos.permite(metodo, principal.roles())) {
            LOG.warn("Permiso denegado en {}: sub={} roles={}", metodo, principal.sub(), principal.roles());
            return cerrar(llamada, ErroresGrpc.permisoDenegado());
        }
        Context contexto = ContextoDeSeguridad.conPrincipal(Context.current(), principal);
        return Contexts.interceptCall(contexto, llamada, cabeceras, siguiente);
    }

    /** tokenDe devuelve el token de la cabecera authorization, o null si falta o usa otro esquema */
    private static String tokenDe(Metadata cabeceras) {
        String valor = cabeceras.get(AUTHORIZATION);
        if (valor == null || !valor.regionMatches(true, 0, ESQUEMA, 0, ESQUEMA.length())) {
            return null;
        }
        return valor.substring(ESQUEMA.length()).strip();
    }

    /** origenDe devuelve el punto del código donde nació una excepción, sin su mensaje */
    private static String origenDe(Exception falla) {
        StackTraceElement[] pila = falla.getStackTrace();
        return pila.length == 0 ? "origen desconocido" : pila[0].toString();
    }

    /** cerrar termina la llamada con el error y devuelve un oyente que ignora los mensajes restantes */
    private static <S, R> ServerCall.Listener<S> cerrar(ServerCall<S, R> llamada, StatusRuntimeException error) {
        llamada.close(error.getStatus(), error.getTrailers());
        return new ServerCall.Listener<>() {
        };
    }
}
