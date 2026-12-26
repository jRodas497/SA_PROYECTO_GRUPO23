package ticketera.plataforma.seguridad;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import ticketera.v1.BoletosServiceGrpc;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.OrdenesServiceGrpc;

/** MatrizDePermisos es el único lugar que define qué roles pueden ejecutar cada método gRPC; un método sin entrada no lo puede ejecutar nadie */
public final class MatrizDePermisos {

    /** COMPRADOR es el rol de quien reserva asientos y crea órdenes */
    private static final String COMPRADOR = "comprador";

    /** ORGANIZADOR_STAFF es el rol del personal del organizador: consulta y valida boletos en la entrada */
    private static final String ORGANIZADOR_STAFF = "organizador-staff";

    /** ADMINISTRADOR es el rol de administración, con acceso de consulta */
    private static final String ADMINISTRADOR = "administrador";

    /** CONSULTA reúne los roles que pueden usar los métodos de lectura */
    private static final Set<String> CONSULTA = Set.of(COMPRADOR, ORGANIZADOR_STAFF, ADMINISTRADOR);

    /** COMPRA reúne los roles que pueden usar los métodos que reservan o compran */
    private static final Set<String> COMPRA = Set.of(COMPRADOR);

    /** ENTRADA reúne los roles que validan boletos en la puerta del evento */
    private static final Set<String> ENTRADA = Set.of(ORGANIZADOR_STAFF);

    /** PREFIJO_SALUD identifica los métodos del protocolo estándar de salud, que no exigen token */
    private static final String PREFIJO_SALUD = "grpc.health.v1.Health/";

    /** ROLES_POR_METODO asocia cada método con sus roles; en ConsultarOrden la restricción a órdenes propias la aplica el servicio */
    private static final Map<String, Set<String>> ROLES_POR_METODO = Map.of(
            CatalogoServiceGrpc.getListarEventosMethod().getFullMethodName(), CONSULTA,
            InventarioServiceGrpc.getObtenerDisponibilidadMethod().getFullMethodName(), CONSULTA,
            InventarioServiceGrpc.getReservarAsientoMethod().getFullMethodName(), COMPRA,
            OrdenesServiceGrpc.getCrearOrdenMethod().getFullMethodName(), COMPRA,
            OrdenesServiceGrpc.getConsultarOrdenMethod().getFullMethodName(), CONSULTA,
            BoletosServiceGrpc.getValidarBoletoMethod().getFullMethodName(), ENTRADA);

    /** MatrizDePermisos es privado porque la clase solo tiene métodos estáticos */
    private MatrizDePermisos() {
    }

    /** esPublico indica si el método, dado por su nombre completo, se puede llamar sin token */
    public static boolean esPublico(String metodo) {
        return metodo.startsWith(PREFIJO_SALUD);
    }

    /** permite indica si alguno de los roles puede ejecutar el método, dado por su nombre completo */
    public static boolean permite(String metodo, Set<String> roles) {
        return !Collections.disjoint(ROLES_POR_METODO.getOrDefault(metodo, Set.of()), roles);
    }
}
