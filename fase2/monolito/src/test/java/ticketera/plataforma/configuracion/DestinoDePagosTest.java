package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import org.springframework.boot.diagnostics.FailureAnalyzer;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;
import ticketera.plataforma.Aplicacion;

/** DestinoDePagosTest prueba la lectura del destino de Pagos y su efecto en los módulos, sin base de datos */
class DestinoDePagosTest {

    /** sinLaPropiedadElDestinoEsEnProceso verifica el valor por defecto */
    @Test
    void sinLaPropiedadElDestinoEsEnProceso() {
        assertEquals(DestinoDePagos.EN_PROCESO, DestinoDePagos.de(new StandardEnvironment()));
    }

    /** losDosValoresAdmitidosSeReconocen verifica en-proceso y grpc */
    @Test
    void losDosValoresAdmitidosSeReconocen() {
        assertEquals(DestinoDePagos.EN_PROCESO, DestinoDePagos.de(con("en-proceso")));
        assertEquals(DestinoDePagos.GRPC, DestinoDePagos.de(con("grpc")));
    }

    /** cualquierOtroValorSeRechazaConUnMensajeQueLoNombra verifica vacíos, mayúsculas y errores de escritura */
    @ParameterizedTest
    @ValueSource(strings = {"remoto", "", "GRPC", "en_proceso", " grpc"})
    void cualquierOtroValorSeRechazaConUnMensajeQueLoNombra(String valor) {
        DestinoDePagosInvalidoException falla =
                assertThrows(DestinoDePagosInvalidoException.class, () -> DestinoDePagos.de(con(valor)));

        assertEquals("La propiedad ticketera.pagos.destino solo admite en-proceso o grpc; se recibió '"
                + valor + "'", falla.getMessage());
    }

    /** elAnalizadorNombraLaVariableQueHayQueCorregir verifica la descripción y la acción que ve quien arranca */
    @Test
    void elAnalizadorNombraLaVariableQueHayQueCorregir() {
        FailureAnalysis analisis = new AnalizadorDeDestinoDePagosInvalido()
                .analyze(new DestinoDePagosInvalidoException("remoto"));

        assertTrue(analisis.getDescription().contains("se recibió 'remoto'"), analisis::getDescription);
        assertTrue(analisis.getAction().contains("TICKETERA_PAGOS_DESTINO"), analisis::getAction);
    }

    /** lasMigracionesRechazanUnDestinoInvalidoAntesDeTocarLaBase verifica que no se migre con un valor desconocido */
    @Test
    void lasMigracionesRechazanUnDestinoInvalidoAntesDeTocarLaBase() {
        StandardEnvironment entorno = new StandardEnvironment();
        entorno.getPropertySources().addFirst(new MapPropertySource("prueba", Map.of(
                "POSTGRES_BASE", "ticketera", "POSTGRES_USUARIO", "monolito", "POSTGRES_CONTRASENA", "x",
                DestinoDePagos.PROPIEDAD, "remoto")));

        DestinoDePagosInvalidoException falla = assertThrows(DestinoDePagosInvalidoException.class,
                () -> MigracionesConfiguracion.migrarAlCrearLaBase(entorno));

        assertTrue(falla.getMessage().contains("se recibió 'remoto'"), falla::getMessage);
    }

    /** elAnalizadorEstaRegistradoEnSpringFactories verifica que el arranque lo use para explicar el valor inválido */
    @Test
    void elAnalizadorEstaRegistradoEnSpringFactories() {
        assertTrue(SpringFactoriesLoader.loadFactoryNames(FailureAnalyzer.class, getClass().getClassLoader())
                .contains(AnalizadorDeDestinoDePagosInvalido.class.getName()));
    }

    /** unDestinoInvalidoDetieneElArranque verifica la aplicación real sin ninguna base y su explicación al usuario */
    @Test
    void unDestinoInvalidoDetieneElArranque() {
        RuntimeException falla = assertThrows(RuntimeException.class,
                () -> new SpringApplicationBuilder(Aplicacion.class)
                        .web(WebApplicationType.NONE)
                        .initializers(SinClasesDePrueba::en)
                        .run("--ticketera.pagos.destino=remoto", "--spring.main.keep-alive=false"));

        FailureAnalysis analisis = new AnalizadorDeDestinoDePagosInvalido().analyze(falla);
        assertNotNull(analisis, falla::toString);
        assertTrue(analisis.getDescription().contains("se recibió 'remoto'"), analisis::getDescription);
        assertTrue(analisis.getAction().contains("TICKETERA_PAGOS_DESTINO"), analisis::getAction);
    }

    /** losModulosPropiosOmitenSoloLosEsquemasDeLosDestinosGrpc verifica las cuatro combinaciones de destinos */
    @Test
    void losModulosPropiosOmitenSoloLosEsquemasDeLosDestinosGrpc() {
        assertEquals(List.of("catalogo", "inventario", "ordenes", "pagos", "notificaciones"),
                ModulosDePersistencia.de(DestinoDeInventario.EN_PROCESO, DestinoDePagos.EN_PROCESO));
        assertEquals(List.of("catalogo", "inventario", "ordenes", "notificaciones"),
                ModulosDePersistencia.de(DestinoDeInventario.EN_PROCESO, DestinoDePagos.GRPC));
        assertEquals(List.of("catalogo", "ordenes", "pagos", "notificaciones"),
                ModulosDePersistencia.de(DestinoDeInventario.GRPC, DestinoDePagos.EN_PROCESO));
        assertEquals(List.of("catalogo", "ordenes", "notificaciones"),
                ModulosDePersistencia.de(DestinoDeInventario.GRPC, DestinoDePagos.GRPC));
    }

    /** elRelayNoPublicaLaOutboxDePagosConGrpc verifica que el relay siga la misma lista que las migraciones */
    @Test
    void elRelayNoPublicaLaOutboxDePagosConGrpc() {
        assertEquals(ModulosDePersistencia.NOMBRES,
                ConfiguracionDeEventos.modulosDelRelay(DestinoDeInventario.EN_PROCESO, DestinoDePagos.EN_PROCESO));
        assertEquals(List.of("catalogo", "inventario", "ordenes", "notificaciones"),
                ConfiguracionDeEventos.modulosDelRelay(DestinoDeInventario.EN_PROCESO, DestinoDePagos.GRPC));
        assertEquals(List.of("catalogo", "ordenes", "notificaciones"),
                ConfiguracionDeEventos.modulosDelRelay(DestinoDeInventario.GRPC, DestinoDePagos.GRPC));
    }

    /** con arma un entorno que solo tiene la propiedad del destino */
    private static Environment con(String valor) {
        StandardEnvironment entorno = new StandardEnvironment();
        entorno.getPropertySources()
                .addFirst(new MapPropertySource("prueba", Map.of(DestinoDePagos.PROPIEDAD, valor)));
        return entorno;
    }
}
