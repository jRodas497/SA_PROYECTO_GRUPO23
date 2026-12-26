package ticketera.plataforma.seguridad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.MethodDescriptor;
import io.grpc.ServiceDescriptor;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ticketera.v1.BoletosServiceGrpc;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.OrdenesServiceGrpc;

/** MatrizDePermisosTest comprueba cada fila de la matriz y que ningún método de los contratos quede sin entrada */
class MatrizDePermisosTest {

    /** aplicaLaFilaDeCadaMetodo verifica qué roles puede usar cada método, escrito con su nombre completo */
    @ParameterizedTest
    @CsvSource({
        "ticketera.v1.CatalogoService/ListarEventos,            true, true,  true",
        "ticketera.v1.InventarioService/ObtenerDisponibilidad,  true, true,  true",
        "ticketera.v1.InventarioService/ReservarAsiento,        true, false, false",
        "ticketera.v1.OrdenesService/CrearOrden,                true, false, false",
        "ticketera.v1.OrdenesService/ConsultarOrden,            true, true,  true",
        "ticketera.v1.BoletosService/ValidarBoleto,             false, true, false"
    })
    void aplicaLaFilaDeCadaMetodo(String metodo, boolean comprador, boolean staff, boolean administrador) {
        assertEquals(comprador, MatrizDePermisos.permite(metodo, Set.of("comprador")));
        assertEquals(staff, MatrizDePermisos.permite(metodo, Set.of("organizador-staff")));
        assertEquals(administrador, MatrizDePermisos.permite(metodo, Set.of("administrador")));
        assertFalse(MatrizDePermisos.esPublico(metodo));
    }

    /** metodosDeLosContratos enumera los métodos de los servicios públicos generados */
    static Stream<String> metodosDeLosContratos() {
        return Stream.of(
                        CatalogoServiceGrpc.getServiceDescriptor(),
                        InventarioServiceGrpc.getServiceDescriptor(),
                        OrdenesServiceGrpc.getServiceDescriptor(),
                        BoletosServiceGrpc.getServiceDescriptor())
                .map(ServiceDescriptor::getMethods)
                .flatMap(metodos -> metodos.stream())
                .map(MethodDescriptor::getFullMethodName);
    }

    /** todosLosMetodosGeneradosTienenEntrada falla cuando un contrato suma un método que la matriz no menciona */
    @ParameterizedTest
    @MethodSource("metodosDeLosContratos")
    void todosLosMetodosGeneradosTienenEntrada(String metodo) {
        assertTrue(MatrizDePermisos.permite(metodo, Set.of("comprador", "organizador-staff", "administrador")),
                () -> "Falta una entrada en MatrizDePermisos para " + metodo);
    }

    /** niegaLosRolesDesconocidosYLaFaltaDeRoles verifica que solo cuentan los roles de la matriz, con mayúsculas exactas */
    @ParameterizedTest
    @MethodSource("metodosDeLosContratos")
    void niegaLosRolesDesconocidosYLaFaltaDeRoles(String metodo) {
        assertFalse(MatrizDePermisos.permite(metodo, Set.of()));
        assertFalse(MatrizDePermisos.permite(metodo, Set.of("organizador", "offline_access", "Comprador")));
    }

    /** bastaUnRolPermitidoEntreVarios verifica que los roles adicionales no quitan permisos */
    @Test
    void bastaUnRolPermitidoEntreVarios() {
        assertTrue(MatrizDePermisos.permite("ticketera.v1.OrdenesService/CrearOrden",
                Set.of("offline_access", "administrador", "comprador")));
    }

    /** niegaUnMetodoDesconocido verifica que un método sin entrada no lo puede ejecutar nadie */
    @ParameterizedTest
    @ValueSource(strings = {
        "ticketera.v1.OrdenesService/CancelarOrden",
        "grpc.reflection.v1.ServerReflection/ServerReflectionInfo",
        ""
    })
    void niegaUnMetodoDesconocido(String metodo) {
        assertFalse(MatrizDePermisos.permite(metodo, Set.of("comprador", "organizador-staff", "administrador")));
        assertFalse(MatrizDePermisos.esPublico(metodo));
    }

    /** laSaludEsPublica verifica que los métodos del protocolo de salud no exigen token */
    @ParameterizedTest
    @ValueSource(strings = {
        "grpc.health.v1.Health/Check",
        "grpc.health.v1.Health/Watch",
        "grpc.health.v1.Health/List"
    })
    void laSaludEsPublica(String metodo) {
        assertTrue(MatrizDePermisos.esPublico(metodo));
    }

    /** unServicioDeNombreParecidoNoEsPublico verifica que el prefijo público termina en el nombre completo del servicio */
    @Test
    void unServicioDeNombreParecidoNoEsPublico() {
        assertFalse(MatrizDePermisos.esPublico("grpc.health.v1.HealthFalso/Check"));
    }
}
