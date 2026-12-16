package ticketera.plataforma.configuracion;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** CondicionDeInventarioPorGrpc se cumple cuando Inventario es el servicio aparte */
final class CondicionDeInventarioPorGrpc implements Condition {

    /** matches lee el destino configurado, que hace fallar el arranque si no es válido */
    @Override
    public boolean matches(ConditionContext contexto, AnnotatedTypeMetadata anotaciones) {
        return DestinoDeInventario.de(contexto.getEnvironment()) == DestinoDeInventario.GRPC;
    }
}
