package ticketera.anomalias.calibracion;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import ticketera.anomalias.calibracion.Calibrador.Candidato;
import ticketera.anomalias.calibracion.Calibrador.Resultado;
import ticketera.anomalias.calibracion.Datos.Episodio;
import ticketera.anomalias.calibracion.Datos.Fila;
import ticketera.anomalias.calibracion.Datos.Tramo;
import ticketera.anomalias.nucleo.ModeloJson;
import ticketera.anomalias.nucleo.Senales;
import ticketera.anomalias.nucleo.Series;

/** Con datos sintéticos: comprueba el procedimiento, no la calidad del modelo. */
class CalibradorTest {

    private static final int PASO = 5;
    private static final List<Candidato> POCOS = List.of(new Candidato(50, 128, 1, 1.0), new Candidato(50, 128, 4, 1.1));

    private static long t(int lectura) {
        return 1000L + lectura * PASO;
    }

    /** 300 lecturas de entrenamiento, 200 de validación y episodios de 30 lecturas cada 100. */
    private static Datos datos(List<Episodio> episodios, double latenciaDeLaFalla) {
        Random azar = new Random(9);
        List<Fila> filas = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            long t = t(i);
            Senales s = Series.normal(i, azar);
            boolean falla = episodios.stream().anyMatch(e -> e.falla() && t >= e.inicio() && t <= e.fin());
            filas.add(i == 700 ? new Fila(t, null, null, null, null)
                    : new Fila(t, falla ? latenciaDeLaFalla : s.latencia(), 0.0, s.trafico(), falla ? 0.5 : 0.0));
        }
        return new Datos("sintetico", "prueba", PASO, "0.5", 0.99, new Tramo(t(0), t(299)), new Tramo(t(300), t(499)), episodios,
                Map.of("pagos", filas));
    }

    private static Episodio episodio(String nombre, String conjunto, boolean falla, int desde) {
        return new Episodio(nombre, "pagos", conjunto, falla, t(desde), t(desde + 30));
    }

    @Test
    void detectaLasFallasYNoLosControles() {
        Datos datos = datos(List.of(episodio("lento", "calibracion", true, 520), episodio("control", "calibracion", false, 620),
                episodio("reservado", "prueba", true, 800)), 0.6);
        Resultado mejor = new Calibrador(datos, 23, "").calibrar(POCOS).getFirst();
        assertThat(mejor.falsasAlarmas()).isZero();
        assertThat(mejor.omitidos("calibracion")).isZero();
        assertThat(mejor.omitidos("prueba")).isZero();
        assertThat(mejor.medidas()).extracting(m -> m.alarma() == null).containsExactly(false, true, false);
        // La sexta lectura sobre el umbral llega como pronto 25 s después de la primera
        assertThat(mejor.medidas().getFirst().alarma()).isBetween(25L, 55L);
        assertThat(mejor.medidas().getFirst().sli()).isZero();
        // 1 % de una hora a unas 20 llamadas por segundo, gastado a 10 por segundo: unos 72 s
        assertThat(mejor.medidas().getFirst().presupuesto()).isBetween(50L, 100L);
    }

    @Test
    void elUmbralNoDependeDeLasFallasInyectadas() {
        List<Episodio> uno = List.of(episodio("lento", "calibracion", true, 520));
        double suave = new Calibrador(datos(uno, 0.05), 23, "").evaluar(POCOS.getFirst()).modelo().umbralPorDefecto();
        double fuerte = new Calibrador(datos(uno, 5.0), 23, "").evaluar(POCOS.getFirst()).modelo().umbralPorDefecto();
        assertThat(suave).isEqualTo(fuerte);
    }

    /** Lo que se midió desde el primer episodio reservado puede ser cualquier cosa: la elección tiene que ser la misma. */
    @Test
    void loReservadoNoCambiaLaEleccion() {
        Datos datos = datos(List.of(episodio("lento", "calibracion", true, 520), episodio("reservado", "prueba", true, 800)), 0.6);
        List<Fila> alteradas = datos.lecturas().get("pagos").stream()
                .map(f -> f.t() < t(800) ? f : new Fila(f.t(), 0.02 + (f.t() % 200) / 100.0, 0.0, 20.0, 0.0)).toList();
        Datos otros = new Datos("sintetico", "prueba", PASO, "0.5", 0.99, datos.entrenamiento(), datos.validacion(),
                datos.episodios(), Map.of("pagos", alteradas));
        Resultado uno = new Calibrador(datos, 23, "").calibrar(Calibrador.rejilla().subList(0, 12)).getFirst();
        Resultado otro = new Calibrador(otros, 23, "").calibrar(Calibrador.rejilla().subList(0, 12)).getFirst();
        assertThat(otro.candidato()).isEqualTo(uno.candidato());
        assertThat(otro.modelo()).isEqualTo(uno.modelo());
        assertThat(otro.falsasEnPrueba()).isPositive();
    }

    @Test
    void unaFallaQueNoSeVeSaleEnElInformeComoNoDetectada() {
        Datos datos = datos(List.of(episodio("imperceptible", "prueba", true, 520)), 0.020);
        List<Resultado> resultados = new Calibrador(datos, 23, "").calibrar(POCOS);
        assertThat(Informe.de(datos, resultados)).contains("| imperceptible | prueba |").contains("**no detectado**");
    }

    @Test
    void seSaltaLasMuestrasQueElEntrenamientoNoLlena() {
        Datos datos = datos(List.of(episodio("lento", "calibracion", true, 520)), 0.6);
        List<Candidato> conUnaImposible = List.of(new Candidato(50, 512, 1, 1.0), POCOS.getFirst());
        assertThat(new Calibrador(datos, 23, "").calibrar(conUnaImposible)).extracting(Resultado::candidato)
                .containsExactly(POCOS.getFirst());
    }

    @Test
    void calibrarDosVecesDaElMismoModelo() {
        Datos datos = datos(List.of(episodio("lento", "calibracion", true, 520)), 0.6);
        byte[] uno = ModeloJson.escribir(new Calibrador(datos, 23, "").calibrar(POCOS).getFirst().modelo());
        byte[] otro = ModeloJson.escribir(new Calibrador(datos, 23, "").calibrar(POCOS).getFirst().modelo());
        assertThat(uno).isEqualTo(otro);
    }
}
