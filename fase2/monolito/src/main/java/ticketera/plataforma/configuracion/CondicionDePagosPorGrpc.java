package ticketera.plataforma.configuracion;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** CondicionDePagosPorGrpc se cumple cuando Pagos es el servicio aparte */
final class CondicionDePagosPorGrpc implements Condition {

    /** matches lee el destino configurado, que hace fallar el arranque si no es válido */
    @Override
    public boolean matches(ConditionContext contexto, AnnotatedTypeMetadata anotaciones) {
        return DestinoDePagos.de(contexto.getEnvironment()) == DestinoDePagos.GRPC;
    }
}
