package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import ticketera.plataforma.Aplicacion;

/** DestinoDeInventarioTest prueba la lectura del destino, sin base de datos */
class DestinoDeInventarioTest {

    /** sinLaPropiedadElDestinoEsEnProceso verifica el valor por defecto */
    @Test
    void sinLaPropiedadElDestinoEsEnProceso() {
        assertEquals(DestinoDeInventario.EN_PROCESO, DestinoDeInventario.de(new StandardEnvironment()));
    }

    /** losDosValoresAdmitidosSeReconocen verifica en-proceso y grpc */
    @Test
    void losDosValoresAdmitidosSeReconocen() {
        assertEquals(DestinoDeInventario.EN_PROCESO, DestinoDeInventario.de(con("en-proceso")));
        assertEquals(DestinoDeInventario.GRPC, DestinoDeInventario.de(con("grpc")));
    }

    /** cualquierOtroValorSeRechazaConUnMensajeQueLoNombra verifica vacíos, mayúsculas y errores de escritura */
    @ParameterizedTest
    @ValueSource(strings = {"remoto", "", "GRPC", "en_proceso", " grpc"})
    void cualquierOtroValorSeRechazaConUnMensajeQueLoNombra(String valor) {
        DestinoDeInventarioInvalidoException falla =
                assertThrows(DestinoDeInventarioInvalidoException.class, () -> DestinoDeInventario.de(con(valor)));

        assertEquals("La propiedad ticketera.inventario.destino solo admite en-proceso o grpc; se recibió '"
                + valor + "'", falla.getMessage());
    }

    /** unValorInvalidoHaceFallarElArranqueAntesDeTocarLaBase verifica la aplicación real sin ninguna base */
    @Test
    void unValorInvalidoHaceFallarElArranqueAntesDeTocarLaBase() {
        RuntimeException falla = assertThrows(RuntimeException.class,
                () -> new SpringApplicationBuilder(Aplicacion.class)
                        .web(WebApplicationType.NONE)
                        .initializers(SinClasesDePrueba::en)
                        .run("--ticketera.inventario.destino=remoto", "--spring.main.keep-alive=false"));

        FailureAnalysis analisis = new AnalizadorDeDestinoInvalido().analyze(falla);
        assertTrue(analisis.getDescription().contains("se recibió 'remoto'"), analisis::getDescription);
        assertTrue(analisis.getAction().contains("TICKETERA_INVENTARIO_DESTINO"), analisis::getAction);
    }

    /** elRelayOmiteInventarioSoloConGrpc verifica la lista de módulos de cada destino */
    @Test
    void elRelayOmiteInventarioSoloConGrpc() {
        assertEquals(ModulosDePersistencia.NOMBRES,
                ConfiguracionDeEventos.modulosDelRelay(DestinoDeInventario.EN_PROCESO, DestinoDePagos.EN_PROCESO));
        assertEquals(List.of("catalogo", "ordenes", "pagos", "notificaciones"),
                ConfiguracionDeEventos.modulosDelRelay(DestinoDeInventario.GRPC, DestinoDePagos.EN_PROCESO));
    }

    /** losModulosPropiosOmitenInventarioSoloConGrpc verifica los esquemas que usa el proceso con cada destino */
    @Test
    void losModulosPropiosOmitenInventarioSoloConGrpc() {
        assertEquals(List.of("catalogo", "inventario", "ordenes", "pagos", "notificaciones"),
                ModulosDePersistencia.de(DestinoDeInventario.EN_PROCESO, DestinoDePagos.EN_PROCESO));
        assertEquals(List.of("catalogo", "ordenes", "pagos", "notificaciones"),
                ModulosDePersistencia.de(DestinoDeInventario.GRPC, DestinoDePagos.EN_PROCESO));
    }

    /** con arma un entorno que solo tiene la propiedad del destino */
    private static Environment con(String valor) {
        StandardEnvironment entorno = new StandardEnvironment();
        entorno.getPropertySources()
                .addFirst(new MapPropertySource("prueba", Map.of(DestinoDeInventario.PROPIEDAD, valor)));
        return entorno;
    }
}
