package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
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

/**
 * PropiedadesDelConsumidorDeLaSagaTest verifica contra el application.yml real los valores por defecto, el nombre de
 * cada variable de entorno y los rechazos al arrancar
 */
class PropiedadesDelConsumidorDeLaSagaTest {

    /** ARCHIVO es el application.yml del monolito, relativo al módulo */
    private static final String ARCHIVO = "src/main/resources/application.yml";

    /** PREFIJO es el nombre de las variables de entorno del consumidor */
    private static final String PREFIJO = "TICKETERA_ORDENES_SAGA_CONSUMIDOR_";

    /** losValoresPorDefectoSonLosDelDiseno verifica 50 eventos, cinco minutos y sesenta segundos */
    @Test
    void losValoresPorDefectoSonLosDelDiseno() {
        PropiedadesDelConsumidorDeLaSaga propiedades = enlazar(Map.of());

        assertEquals(50, propiedades.maxPollRegistros());
        assertEquals(Duration.ofMinutes(5), propiedades.maxPollIntervalo());
        assertEquals(Duration.ofSeconds(60), propiedades.presupuestoPoll());
    }

    /** cadaVariableDeEntornoCambiaSuPropiedad verifica el nombre de las tres variables */
    @Test
    void cadaVariableDeEntornoCambiaSuPropiedad() {
        PropiedadesDelConsumidorDeLaSaga propiedades = enlazar(Map.of(
                PREFIJO + "MAX_POLL_REGISTROS", "10",
                PREFIJO + "MAX_POLL_INTERVALO", "10m",
                PREFIJO + "PRESUPUESTO_POLL", "90s"));

        assertEquals(10, propiedades.maxPollRegistros());
        assertEquals(Duration.ofMinutes(10), propiedades.maxPollIntervalo());
        assertEquals(Duration.ofSeconds(90), propiedades.presupuestoPoll());
    }

    /** unNumeroDeEventosMenorQueUnoNoSeAcepta verifica el cero y los negativos */
    @Test
    void unNumeroDeEventosMenorQueUnoNoSeAcepta() {
        for (int invalido : new int[] {0, -1}) {
            IllegalArgumentException falla = assertThrows(IllegalArgumentException.class,
                    () -> new PropiedadesDelConsumidorDeLaSaga(invalido, Duration.ofMinutes(5),
                            Duration.ofSeconds(60)));

            assertTrue(falla.getMessage().contains("max-poll-registros"), falla.getMessage());
        }
    }

    /** lasDuracionesQueFaltanOQueNoSonPositivasNoSeAceptan verifica nulos, cero y negativos de las dos duraciones */
    @Test
    void lasDuracionesQueFaltanOQueNoSonPositivasNoSeAceptan() {
        for (Duration invalida : new Duration[] {null, Duration.ZERO, Duration.ofSeconds(-1)}) {
            IllegalArgumentException sinIntervalo = assertThrows(IllegalArgumentException.class,
                    () -> new PropiedadesDelConsumidorDeLaSaga(50, invalida, Duration.ofSeconds(60)));
            IllegalArgumentException sinPresupuesto = assertThrows(IllegalArgumentException.class,
                    () -> new PropiedadesDelConsumidorDeLaSaga(50, Duration.ofMinutes(5), invalida));

            assertTrue(sinIntervalo.getMessage().contains("max-poll-intervalo"), sinIntervalo.getMessage());
            assertTrue(sinPresupuesto.getMessage().contains("presupuesto-poll"), sinPresupuesto.getMessage());
        }
    }

    /** unPresupuestoMayorQueLaMitadDelIntervaloNoSeAcepta verifica el límite exacto y un segundo de más */
    @Test
    void unPresupuestoMayorQueLaMitadDelIntervaloNoSeAcepta() {
        assertDoesNotThrow(() -> new PropiedadesDelConsumidorDeLaSaga(50, Duration.ofMinutes(5),
                Duration.ofSeconds(150)));

        IllegalArgumentException falla = assertThrows(IllegalArgumentException.class,
                () -> new PropiedadesDelConsumidorDeLaSaga(50, Duration.ofMinutes(5), Duration.ofSeconds(151)));

        assertTrue(falla.getMessage().contains("presupuesto-poll"), falla.getMessage());
        assertTrue(falla.getMessage().contains("mitad"), falla.getMessage());
    }

    /** unaPropiedadInvalidaImpideElArranqueConUnMensajeClaro verifica el rechazo al enlazar el archivo real */
    @Test
    void unaPropiedadInvalidaImpideElArranqueConUnMensajeClaro() {
        BindException falla = assertThrows(BindException.class, () -> enlazar(Map.of(
                PREFIJO + "PRESUPUESTO_POLL", "200s")));

        assertTrue(mensajes(falla).contains("presupuesto-poll"), mensajes(falla));
    }

    /** enlazar lee el application.yml real con las variables de entorno de la prueba por delante */
    private static PropiedadesDelConsumidorDeLaSaga enlazar(Map<String, Object> entorno) {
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
        Binder binder = new Binder(ConfigurationPropertySources.from(fuentes),
                new PropertySourcesPlaceholdersResolver(fuentes));
        return binder.bind("ticketera.ordenes.saga.consumidor",
                Bindable.of(PropiedadesDelConsumidorDeLaSaga.class)).get();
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
