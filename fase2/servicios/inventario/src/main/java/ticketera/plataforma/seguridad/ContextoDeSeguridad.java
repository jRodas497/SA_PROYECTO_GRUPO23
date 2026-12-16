package ticketera.plataforma.seguridad;

import io.grpc.Context;
import java.util.Optional;

/** ContextoDeSeguridad guarda el principal en el contexto de gRPC de cada llamada para que lo lean los servicios */
public final class ContextoDeSeguridad {

    /** PRINCIPAL es la clave del contexto de gRPC bajo la que viaja el principal autenticado */
    private static final Context.Key<PrincipalAutenticado> PRINCIPAL = Context.key("ticketera.principal");

    /** ContextoDeSeguridad es privado porque la clase solo tiene métodos estáticos */
    private ContextoDeSeguridad() {
    }

    /** conPrincipal recibe un contexto y un principal, y devuelve un contexto hijo que lo lleva */
    public static Context conPrincipal(Context contexto, PrincipalAutenticado principal) {
        return contexto.withValue(PRINCIPAL, principal);
    }

    /** principalActual devuelve el principal de la llamada en curso, vacío si el método es público o no hay llamada */
    public static Optional<PrincipalAutenticado> principalActual() {
        return Optional.ofNullable(PRINCIPAL.get());
    }
}
