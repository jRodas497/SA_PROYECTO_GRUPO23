package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import ticketera.plataforma.resiliencia.ParametrosDeResiliencia;

/**
 * PropiedadesDeResilienciaTest verifica contra el application.yml real los valores por defecto, el nombre de cada
 * variable de entorno y los rechazos al arrancar
 */
class PropiedadesDeResilienciaTest {

    /** ARCHIVO es el application.yml del monolito, relativo al módulo */
    private static final String ARCHIVO = "src/main/resources/application.yml";

    /** Servicio describe un bloque de propiedades: su nombre, su parte de la variable y cómo se lee */
    private record Servicio(String bloque, String variable,
            Function<PropiedadesDeResiliencia, ParametrosDeResiliencia> leer) {

        /** toString devuelve el nombre del bloque para que los reportes de las pruebas lo muestren */
        @Override
        public String toString() {
            return bloque;
        }
    }

    /** Campo describe una propiedad: su nombre, su sufijo de variable, un valor de prueba y su valor por defecto */
    private record Campo(String propiedad, String sufijo, String valor, Function<ParametrosDeResiliencia, Object> leer,
            Object esperado, String textoPorDefecto, Object porDefecto) {

        /** toString devuelve el nombre de la propiedad para que los reportes de las pruebas lo muestren */
        @Override
        public String toString() {
            return propiedad;
        }
    }

    /** SERVICIOS son los dos bloques de ticketera.resiliencia */
    private static final List<Servicio> SERVICIOS = List.of(
            new Servicio("pagos", "PAGOS", PropiedadesDeResiliencia::pagos),
            new Servicio("inventario", "INVENTARIO", PropiedadesDeResiliencia::inventario));

    /** CAMPOS lista las trece propiedades de cada servicio con su valor por defecto */
    private static final List<Campo> CAMPOS = List.of(
            new Campo("intentos-maximos", "INTENTOS_MAXIMOS", "3", ParametrosDeResiliencia::intentosMaximos, 3, "2", 2),
            new Campo("espera-inicial", "ESPERA_INICIAL", "300ms", ParametrosDeResiliencia::esperaInicial,
                    Duration.ofMillis(300), "200ms", Duration.ofMillis(200)),
            new Campo("multiplicador", "MULTIPLICADOR", "3.0", ParametrosDeResiliencia::multiplicador, 3.0, "2.0",
                    2.0),
            new Campo("jitter", "JITTER", "0.25", ParametrosDeResiliencia::jitter, 0.25, "0.5", 0.5),
            new Campo("ventana", "VENTANA", "30", ParametrosDeResiliencia::ventana, 30, "20", 20),
            new Campo("minimo-llamadas", "MINIMO_LLAMADAS", "5", ParametrosDeResiliencia::minimoLlamadas, 5, "10",
                    10),
            new Campo("umbral-fallas", "UMBRAL_FALLAS", "60", ParametrosDeResiliencia::umbralFallas, 60, "50", 50),
            new Campo("umbral-lentas", "UMBRAL_LENTAS", "70", ParametrosDeResiliencia::umbralLentas, 70, "50", 50),
            new Campo("llamada-lenta", "LLAMADA_LENTA", "2s", ParametrosDeResiliencia::llamadaLenta,
                    Duration.ofSeconds(2), "1s", Duration.ofSeconds(1)),
            new Campo("espera-abierto", "ESPERA_ABIERTO", "30s", ParametrosDeResiliencia::esperaAbierto,
                    Duration.ofSeconds(30), "10s", Duration.ofSeconds(10)),
            new Campo("llamadas-prueba", "LLAMADAS_PRUEBA", "5", ParametrosDeResiliencia::llamadasPrueba, 5, "3", 3),
            new Campo("concurrentes", "CONCURRENTES", "20", ParametrosDeResiliencia::concurrentes, 20, "10", 10),
            new Campo("espera-bulkhead", "ESPERA_BULKHEAD", "50ms", ParametrosDeResiliencia::esperaBulkhead,
                    Duration.ofMillis(50), "0ms", Duration.ZERO));

    /** camposPorServicio combina cada servicio con cada propiedad */
    static Stream<Arguments> camposPorServicio() {
        return SERVICIOS.stream().flatMap(servicio -> CAMPOS.stream().map(campo -> Arguments.of(servicio, campo)));
    }

    /** rechazos entrega un valor inválido de cada propiedad con el nombre que debe aparecer en el error */
    static Stream<Arguments> rechazos() {
        return Stream.of(
                Arguments.of("INTENTOS_MAXIMOS", "0", "intentos-maximos"),
                Arguments.of("ESPERA_INICIAL", "0ms", "espera-inicial"),
                Arguments.of("ESPERA_INICIAL", "500us", "espera-inicial"),
                Arguments.of("MULTIPLICADOR", "0.5", "multiplicador"),
                Arguments.of("MULTIPLICADOR", "0.99", "multiplicador"),
                Arguments.of("MULTIPLICADOR", "-2", "multiplicador"),
                Arguments.of("JITTER", "1.0", "jitter"),
                Arguments.of("JITTER", "-0.1", "jitter"),
                Arguments.of("VENTANA", "0", "ventana"),
                Arguments.of("MINIMO_LLAMADAS", "0", "minimo-llamadas"),
                Arguments.of("MINIMO_LLAMADAS", "21", "minimo-llamadas"),
                Arguments.of("UMBRAL_FALLAS", "0", "umbral-fallas"),
                Arguments.of("UMBRAL_FALLAS", "101", "umbral-fallas"),
                Arguments.of("UMBRAL_LENTAS", "0", "umbral-lentas"),
                Arguments.of("UMBRAL_LENTAS", "101", "umbral-lentas"),
                Arguments.of("LLAMADA_LENTA", "0s", "llamada-lenta"),
                Arguments.of("ESPERA_ABIERTO", "0s", "espera-abierto"),
                Arguments.of("LLAMADAS_PRUEBA", "0", "llamadas-prueba"),
                Arguments.of("CONCURRENTES", "0", "concurrentes"),
                Arguments.of("ESPERA_BULKHEAD", "-1ms", "espera-bulkhead"));
    }

    /** sinVariablesTraeLosValoresPorDefectoDeLosDosServicios verifica los trece valores de cada servicio */
    @Test
    void sinVariablesTraeLosValoresPorDefectoDeLosDosServicios() {
        PropiedadesDeResiliencia propiedades = enlazar(Map.of());

        for (Servicio servicio : SERVICIOS) {
            for (Campo campo : CAMPOS) {
                assertEquals(campo.porDefecto(), campo.leer().apply(servicio.leer().apply(propiedades)),
                        servicio.bloque() + " " + campo.propiedad());
            }
        }
    }

    /** cadaVariableCambiaSoloLaPropiedadDeSuServicio verifica el nombre de la variable de cada propiedad */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("camposPorServicio")
    void cadaVariableCambiaSoloLaPropiedadDeSuServicio(Servicio servicio, Campo campo) {
        String variable = "TICKETERA_RESILIENCIA_" + servicio.variable() + "_" + campo.sufijo();

        PropiedadesDeResiliencia propiedades = enlazar(Map.of(variable, campo.valor()));

        assertEquals(campo.esperado(), campo.leer().apply(servicio.leer().apply(propiedades)), variable);
        for (Servicio otro : SERVICIOS) {
            if (otro != servicio) {
                assertEquals(campo.porDefecto(), campo.leer().apply(otro.leer().apply(propiedades)),
                        "el otro servicio no cambia");
            }
        }
    }

    /** unValorFueraDeRangoImpideArrancarYNombraLaPropiedad verifica el rechazo de cada valor inválido */
    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("rechazos")
    void unValorFueraDeRangoImpideArrancarYNombraLaPropiedad(String sufijo, String valor, String propiedad) {
        for (Servicio servicio : SERVICIOS) {
            Map<String, Object> entorno = Map.of("TICKETERA_RESILIENCIA_" + servicio.variable() + "_" + sufijo, valor);

            BindException falla = assertThrows(BindException.class, () -> enlazar(entorno));

            assertTrue(mensajes(falla).contains("La propiedad " + propiedad + " "), mensajes(falla));
            assertTrue(mensajes(falla).contains("ticketera.resiliencia." + servicio.bloque()),
                    "el error dice qué bloque falló: " + mensajes(falla));
        }
    }

    /** unMultiplicadorMenorQueUnoSeRechazaConSuPropioMensajeYUnoSeAcepta verifica el límite del multiplicador */
    @Test
    void unMultiplicadorMenorQueUnoSeRechazaConSuPropioMensajeYUnoSeAcepta() {
        for (Servicio servicio : SERVICIOS) {
            String variable = "TICKETERA_RESILIENCIA_" + servicio.variable() + "_MULTIPLICADOR";

            BindException falla = assertThrows(BindException.class, () -> enlazar(Map.of(variable, "0.99")));

            assertTrue(mensajes(falla).contains("multiplicador tiene que ser mayor o igual que 1"), mensajes(falla));
            assertEquals(1.0, servicio.leer().apply(enlazar(Map.of(variable, "1.0"))).multiplicador());
        }
    }

    /** sinElBloqueDeUnServicioImpideArrancarYLoNombra verifica que Inventario no puede quedar sin valores */
    @Test
    void sinElBloqueDeUnServicioImpideArrancarYLoNombra() {
        Map<String, Object> soloPagos = new LinkedHashMap<>();
        for (Campo campo : CAMPOS) {
            soloPagos.put("ticketera.resiliencia.pagos." + campo.propiedad(), campo.textoPorDefecto());
        }
        MutablePropertySources fuentes = new MutablePropertySources();
        fuentes.addFirst(new MapPropertySource("solo-pagos", soloPagos));

        BindException falla = assertThrows(BindException.class, () -> enlazar(fuentes));

        assertTrue(mensajes(falla).contains("ticketera.resiliencia.inventario"), mensajes(falla));
    }

    /** unaDuracionAusenteImpideCrearLosParametros verifica el rechazo de una duración nula */
    @Test
    void unaDuracionAusenteImpideCrearLosParametros() {
        IllegalArgumentException falla = assertThrows(IllegalArgumentException.class,
                () -> new ParametrosDeResiliencia(2, null, 2.0, 0.5, 20, 10, 50, 50, Duration.ofSeconds(1),
                        Duration.ofSeconds(10), 3, 10, Duration.ZERO));

        assertTrue(falla.getMessage().contains("espera-inicial"));
    }

    /** enlazar lee el application.yml real con las variables de entorno de la prueba por delante */
    private static PropiedadesDeResiliencia enlazar(Map<String, Object> entorno) {
        MutablePropertySources fuentes = new MutablePropertySources();
        fuentes.addFirst(new MapPropertySource("entorno", new LinkedHashMap<>(entorno)));
        try {
            for (PropertySource<?> fuente : new YamlPropertySourceLoader()
                    .load("application", new FileSystemResource(ARCHIVO))) {
                fuentes.addLast(fuente);
            }
        } catch (IOException falla) {
            throw new UncheckedIOException(falla);
        }
        return enlazar(fuentes);
    }

    /** enlazar enlaza ticketera.resiliencia con las fuentes dadas y resuelve los marcadores de las variables */
    private static PropiedadesDeResiliencia enlazar(MutablePropertySources fuentes) {
        Binder binder = new Binder(ConfigurationPropertySources.from(fuentes),
                new PropertySourcesPlaceholdersResolver(fuentes));
        return binder.bind("ticketera.resiliencia", Bindable.of(PropiedadesDeResiliencia.class)).get();
    }

    /** mensajes junta el mensaje de la falla y los de todas sus causas */
    private static String mensajes(Throwable falla) {
        StringBuilder texto = new StringBuilder();
        for (Throwable actual = falla; actual != null; actual = actual.getCause()) {
            texto.append(actual.getMessage()).append(" | ");
        }
        return texto.toString();
    }
}
