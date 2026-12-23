package ticketera.anomalias.nucleo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import ticketera.anomalias.nucleo.Lectura.Estado;

class VigilanteTest {

    private static final Parametros PARAMETROS = new Parametros(50, 128, 4, 23, 200, 20);
    private static final double UMBRAL = 1.8;

    private static Vigilante entrenado() {
        return new Vigilante(PARAMETROS, new LineaBase(UMBRAL, Series.normales(400, 1)));
    }

    private static List<Double> puntajes(Vigilante v, List<Senales> lecturas) {
        return lecturas.stream().map(l -> v.observar(l).puntaje()).filter(p -> !p.isNaN()).toList();
    }

    private static Lectura repetir(Vigilante v, Senales senales, int veces) {
        Lectura ultima = null;
        for (int i = 0; i < veces; i++) {
            ultima = v.observar(senales);
        }
        return ultima;
    }

    @Test
    void laMismaHistoriaDaExactamenteLosMismosPuntajes() {
        List<Senales> lecturas = Series.normales(100, 2);
        List<Double> una = puntajes(entrenado(), lecturas);
        assertThat(una).hasSize(97).isEqualTo(puntajes(entrenado(), lecturas));
    }

    @Test
    void lasTresSenalesSuperanLoNormalYLaAtribucionDiceCual() {
        double normal = puntajes(entrenado(), Series.normales(200, 3)).stream().mapToDouble(p -> p).max().orElseThrow();
        assertThat(normal).isLessThan(UMBRAL);

        Lectura lenta = repetir(entrenado(), new Senales(0.120, 0, 20), 4);
        Lectura conErrores = repetir(entrenado(), new Senales(0.020, 0.10, 20), 4);
        Lectura saturada = repetir(entrenado(), new Senales(0.020, 0, 200), 4);

        assertThat(List.of(lenta.puntaje(), conErrores.puntaje(), saturada.puntaje())).allMatch(p -> p > UMBRAL);
        assertThat(mayor(lenta)).isEqualTo(Senal.LATENCIA);
        assertThat(mayor(conErrores)).isEqualTo(Senal.ERRORES);
        assertThat(mayor(saturada)).isEqualTo(Senal.TRAFICO);
        assertThat(lenta.contribucion().values().stream().mapToDouble(c -> c).sum()).isCloseTo(lenta.puntaje(), within(0.05));
    }

    /**
     * Esto no lo ve ningún umbral por señal: la latencia y el tráfico están cada uno en su rango de siempre, pero nunca se
     * habían visto juntos así.
     */
    @Test
    void detectaUnaCombinacionRaraDeValoresNormales() {
        Random azar = new Random(4);
        List<Senales> historia = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            double carga = 0.5 + 0.5 * Math.sin(i / 27.0); // con más tráfico, más latencia
            historia.add(new Senales(0.010 + 0.090 * carga + 0.001 * azar.nextGaussian(), 0, 10 + 90 * carga));
        }
        double esperable = repetir(new Vigilante(PARAMETROS, new LineaBase(UMBRAL, historia)),
                new Senales(0.096, 0, 96), 4).puntaje();
        double raro = repetir(new Vigilante(PARAMETROS, new LineaBase(UMBRAL, historia)),
                new Senales(0.096, 0, 14), 4).puntaje();
        assertThat(raro).isGreaterThan(1.3 * esperable);
    }

    @Test
    void sinLineaBasePrimeroLaAprende() {
        Vigilante v = new Vigilante(PARAMETROS, UMBRAL);
        List<Senales> lecturas = Series.normales(300, 5);
        for (int i = 0; i < 200; i++) {
            assertThat(v.observar(lecturas.get(i)).estado()).isEqualTo(Estado.CALENTANDO);
        }
        // Ya hay bosque; faltan las lecturas de la primera ventana
        for (int i = 200; i < 203; i++) {
            assertThat(v.observar(lecturas.get(i)).estado()).isEqualTo(Estado.CALENTANDO);
        }
        assertThat(v.observar(lecturas.get(203)).estado()).isEqualTo(Estado.EVALUADA);
        assertThat(repetir(v, new Senales(0.300, 0, 20), 4).puntaje()).isGreaterThan(UMBRAL);
    }

    @Test
    void unHuecoEmpiezaLaVentanaDeNuevo() {
        Vigilante v = entrenado();
        Senales normal = new Senales(0.020, 0, 20);
        assertThat(repetir(v, normal, 4).estado()).isEqualTo(Estado.EVALUADA);
        Lectura hueco = v.sinLectura(Estado.SIN_DATOS);
        assertThat(hueco.estado()).isEqualTo(Estado.SIN_DATOS);
        assertThat(hueco.puntaje()).isNaN();
        assertThat(repetir(v, normal, 3).estado()).isEqualTo(Estado.CALENTANDO);
        assertThat(v.observar(normal).estado()).isEqualTo(Estado.EVALUADA);
    }

    @Test
    void noAprendeUnIncidentePeroSiUnCambioQueSeQueda() {
        Vigilante v = entrenado();
        Senales lento = new Senales(0.120, 0, 20);
        // El límite es de 20 lecturas anómalas seguidas: hasta ahí el puntaje no baja por costumbre
        double alPrincipio = repetir(v, lento, 5).puntaje();
        assertThat(repetir(v, lento, 14).puntaje()).isEqualTo(alPrincipio).isGreaterThan(UMBRAL);
        assertThat(repetir(v, lento, 200).puntaje()).isLessThan(UMBRAL);
    }

    @Test
    void unaLineaBaseCortaNoSeAcepta() {
        assertThatThrownBy(() -> new Vigilante(PARAMETROS, new LineaBase(UMBRAL, Series.normales(50, 1))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("50 lecturas");
    }

    @Test
    void elModeloSobreviveAlViajePorJson() {
        List<Senales> lecturas = new ArrayList<>(Series.normales(400, 1));
        lecturas.set(200, null); // un hueco de la captura
        Modelo modelo = new Modelo("prueba", "2026-12-22T00:00:00Z", PARAMETROS, UMBRAL,
                java.util.Map.of("pagos", new LineaBase(UMBRAL, lecturas)));
        Modelo leido = ModeloJson.leer(ModeloJson.escribir(modelo));
        assertThat(leido).isEqualTo(modelo);
        assertThat(puntajes(leido.vigilantePara("pagos"), Series.normales(50, 6)))
                .isEqualTo(puntajes(modelo.vigilantePara("pagos"), Series.normales(50, 6)));
    }

    @Test
    void lasSenalesImposiblesSeRechazan() {
        assertThatThrownBy(() -> new Senales(Double.NaN, 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Senales(0.1, 1.5, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Senales(0.1, 0, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    private static Senal mayor(Lectura l) {
        return l.contribucion().entrySet().stream().max(java.util.Map.Entry.comparingByValue()).orElseThrow().getKey();
    }
}
