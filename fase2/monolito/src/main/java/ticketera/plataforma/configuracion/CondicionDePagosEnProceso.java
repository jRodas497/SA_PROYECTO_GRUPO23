package ticketera.plataforma.configuracion;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** CondicionDePagosEnProceso se cumple cuando Pagos se atiende dentro del monolito */
final class CondicionDePagosEnProceso implements Condition {

    /** matches lee el destino configurado, que hace fallar el arranque si no es válido */
    @Override
    public boolean matches(ConditionContext contexto, AnnotatedTypeMetadata anotaciones) {
        return DestinoDePagos.de(contexto.getEnvironment()) == DestinoDePagos.EN_PROCESO;
    }
}
