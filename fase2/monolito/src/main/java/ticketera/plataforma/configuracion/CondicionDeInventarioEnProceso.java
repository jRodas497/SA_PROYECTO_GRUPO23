package ticketera.plataforma.configuracion;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** CondicionDeInventarioEnProceso se cumple cuando Inventario se atiende dentro del monolito */
final class CondicionDeInventarioEnProceso implements Condition {

    /** matches lee el destino configurado, que hace fallar el arranque si no es válido */
    @Override
    public boolean matches(ConditionContext contexto, AnnotatedTypeMetadata anotaciones) {
        return DestinoDeInventario.de(contexto.getEnvironment()) == DestinoDeInventario.EN_PROCESO;
    }
}
