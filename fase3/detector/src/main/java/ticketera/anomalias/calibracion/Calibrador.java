package ticketera.anomalias.calibracion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToDoubleFunction;
import ticketera.anomalias.calibracion.Datos.Episodio;
import ticketera.anomalias.calibracion.Datos.Fila;
import ticketera.anomalias.nucleo.Lectura;
import ticketera.anomalias.nucleo.LineaBase;
import ticketera.anomalias.nucleo.Modelo;
import ticketera.anomalias.nucleo.Parametros;
import ticketera.anomalias.nucleo.Senales;
import ticketera.anomalias.nucleo.Vigilante;

/**
 * Elige los parámetros del bosque y el umbral, y mide el resultado.
 *
 * <ol>
 *   <li>El bosque se construye con el tramo de entrenamiento.
 *   <li>El umbral sale solo de datos normales: el puntaje más alto del tramo de validación, por un margen. No usa las anomalías, así que no se ajusta a las que se inyectaron.
 *   <li>Entre combinaciones se prefiere la de menos falsas alarmas y después la que detecta más episodios de calibración.
 *       De las que tardan casi lo mismo que la más rápida ({@link #DEMORA_ACEPTADA}), la de más margen: el tramo normal es
 *       corto y no contiene todo lo normal. Nada de lo que ocurre desde el primer episodio de prueba influye.
 * </ol>
 */
public final class Calibrador {

    /**
     * Lecturas seguidas sobre el umbral que cuentan como alarma: 30 s, como el «for» de la regla de Prometheus. En un
     * despliegue el pod nuevo no tiene rate() hasta su segundo scrape, y el tráfico medido cae hasta un minuto sin que falle nada.
     */
    static final int SEGUIDAS = 6;
    /** Segundos después de una falla en los que el puntaje todavía la ve: la ventana de rate() más la del bosque. */
    static final int COLA = 120;
    /** Segundos de más, sobre la combinación más rápida, que se aceptan a cambio de un umbral más holgado. */
    static final double DEMORA_ACEPTADA = 10;
    static final double TRAFICO_MINIMO = 0.5;
    private static final int LIMITE_SIN_APRENDER = 360;

    public record Candidato(int arboles, int muestra, int ventana, double margen) {
        String nombre() {
            return "a%d-m%d-v%d-x%s".formatted(arboles, muestra, ventana, margen);
        }
    }

    /**
     * Lo que pasó en un episodio. Las demoras son segundos desde la inyección; null, no ocurrió dentro del episodio.
     *
     * @param sli         primera lectura en que la proporción de llamadas malas supera la que admite el SLO
     * @param presupuesto momento en que las llamadas malas agotan el presupuesto de error de una hora
     */
    public record Medida(Episodio episodio, double puntajeMaximo, Long alarma, Long sli, Long presupuesto) {
    }

    /**
     * @param falsasAlarmas     antes del primer episodio de prueba; con ellas se elige
     * @param falsasEnPrueba    desde ahí; solo se informan
     * @param normalSobreUmbral proporción de lecturas normales que pasan el umbral, aunque no lleguen a ser alarma
     */
    public record Resultado(Candidato candidato, Modelo modelo, List<Medida> medidas, int falsasAlarmas,
            int falsasEnPrueba, double normalSobreUmbral, double horasNormales) {

        long omitidos(String conjunto) {
            return de(conjunto).filter(m -> m.alarma() == null).count();
        }

        long fallas(String conjunto) {
            return de(conjunto).count();
        }

        double demoraMedia(String conjunto) {
            return de(conjunto).filter(m -> m.alarma() != null).mapToLong(Medida::alarma).average().orElse(Double.NaN);
        }

        private java.util.stream.Stream<Medida> de(String conjunto) {
            return medidas.stream().filter(m -> m.episodio().falla() && m.episodio().conjunto().equals(conjunto));
        }
    }

    private final Datos datos;
    private final long semilla;
    private final String creado;

    public Calibrador(Datos datos, long semilla, String creado) {
        this.datos = datos;
        this.semilla = semilla;
        this.creado = creado;
    }

    static List<Candidato> rejilla() {
        List<Candidato> candidatos = new ArrayList<>();
        for (int arboles : new int[] {50, 100}) {
            for (int muestra : new int[] {64, 128, 256}) {
                for (int ventana : new int[] {1, 4, 8}) {
                    for (double margen : new double[] {1.0, 1.1, 1.25, 1.5, 2.0}) {
                        candidatos.add(new Candidato(arboles, muestra, ventana, margen));
                    }
                }
            }
        }
        return candidatos;
    }

    /** Todos los resultados, del mejor al peor. Se saltan las combinaciones con una muestra que el entrenamiento no llena. */
    public List<Resultado> calibrar(List<Candidato> candidatos) {
        Comparator<Resultado> aciertos = Comparator.comparingInt(Resultado::falsasAlarmas)
                .thenComparingLong(r -> r.omitidos("calibracion"));
        ToDoubleFunction<Resultado> demora = r -> r.demoraMedia("calibracion");
        long disponibles = datos.lecturas().values().stream().mapToLong(filas -> filas.stream()
                .filter(f -> datos.entrenamiento().contiene(f.t()) && f.senales(TRAFICO_MINIMO) != null).count()).min().orElse(0);
        List<Candidato> posibles = candidatos.stream().filter(c -> c.muestra() + c.ventana() <= disponibles).toList();
        if (posibles.isEmpty()) {
            throw new IllegalArgumentException("El entrenamiento solo tiene %d lecturas útiles".formatted(disponibles));
        }
        List<Resultado> resultados = posibles.parallelStream().map(this::evaluar)
                .sorted(aciertos.thenComparingDouble(demora)).toList();
        double limite = demora.applyAsDouble(resultados.getFirst()) + DEMORA_ACEPTADA;
        return resultados.stream().sorted(aciertos
                .thenComparing(r -> demora.applyAsDouble(r) > limite)
                .thenComparingDouble(r -> -r.candidato().margen())
                .thenComparingDouble(demora)
                .thenComparingInt(r -> r.candidato().arboles() * r.candidato().muestra() * r.candidato().ventana())).toList();
    }

    Resultado evaluar(Candidato c) {
        Parametros parametros = new Parametros(c.arboles(), c.muestra(), c.ventana(), semilla,
                Math.max(c.muestra() + c.ventana(), 360), LIMITE_SIN_APRENDER);
        Map<String, LineaBase> bases = new TreeMap<>();
        List<Medida> medidas = new ArrayList<>();
        int falsas = 0;
        int falsasEnPrueba = 0;
        int sobreUmbral = 0;
        int normales = 0;
        for (var servicio : datos.lecturas().entrySet()) {
            LineaBase base = lineaBase(parametros, c.margen(), servicio.getValue());
            bases.put(servicio.getKey(), base);
            Recorrido r = recorrer(new Vigilante(parametros, base), servicio.getKey(), servicio.getValue());
            medidas.addAll(r.medidas);
            falsas += r.falsas;
            falsasEnPrueba += r.falsasEnPrueba;
            sobreUmbral += r.sobreUmbral;
            normales += r.normales;
        }
        double porDefecto = bases.values().stream().mapToDouble(LineaBase::umbral).max().orElseThrow();
        return new Resultado(c, new Modelo(datos.origen(), creado, parametros, porDefecto, bases), medidas, falsas, falsasEnPrueba,
                (double) sobreUmbral / normales, normales * datos.paso() / 3600.0);
    }

    private LineaBase lineaBase(Parametros parametros, double margen, List<Fila> filas) {
        List<Senales> normales = new ArrayList<>();
        for (Fila f : filas) {
            if (datos.entrenamiento().contiene(f.t())) {
                normales.add(f.senales(TRAFICO_MINIMO));
            }
        }
        Vigilante vigilante = new Vigilante(parametros, new LineaBase(Double.POSITIVE_INFINITY, normales));
        List<Double> puntajes = new ArrayList<>();
        for (Fila f : filas) {
            if (datos.validacion().contiene(f.t())) {
                double puntaje = observar(vigilante, f).puntaje();
                puntajes.add(Double.isNaN(puntaje) ? Double.NEGATIVE_INFINITY : puntaje);
            }
        }
        double maximo = puntajes.stream().mapToDouble(p -> p).max().orElse(Double.NaN);
        if (!Double.isFinite(maximo)) {
            throw new IllegalArgumentException("El tramo de validación no tiene lecturas con datos");
        }
        // Redondeado hacia arriba, para que el número que se comunica sea exactamente el que se usa
        return new LineaBase(Math.ceil(maximo * margen * 100) / 100, normales);
    }

    private static final class Recorrido {
        final List<Medida> medidas = new ArrayList<>();
        int falsas;
        int falsasEnPrueba;
        int sobreUmbral;
        int normales;
    }

    /** Pasa todo lo que siguió al entrenamiento por un vigilante, igual que lo haría el servicio en vivo. */
    private Recorrido recorrer(Vigilante vigilante, String servicio, List<Fila> filas) {
        Recorrido r = new Recorrido();
        List<Long> alarmas = new ArrayList<>();
        Map<Long, Double> puntajes = new TreeMap<>();
        long inicioDePrueba = datos.episodios().stream().filter(e -> e.conjunto().equals("prueba"))
                .mapToLong(Episodio::inicio).min().orElse(Long.MAX_VALUE);
        int seguidas = 0;
        for (Fila f : filas) {
            if (f.t() < datos.validacion().inicio()) {
                continue;
            }
            double puntaje = observar(vigilante, f).puntaje();
            puntajes.put(f.t(), puntaje);
            seguidas = puntaje > vigilante.umbral() ? seguidas + 1 : 0;
            boolean normal = fallaEn(servicio, f.t()) == null;
            if (seguidas == SEGUIDAS) {
                alarmas.add(f.t());
                if (normal && f.t() < inicioDePrueba) {
                    r.falsas++;
                } else if (normal) {
                    r.falsasEnPrueba++;
                }
            }
            if (normal && !Double.isNaN(puntaje)) {
                r.normales++;
                r.sobreUmbral += seguidas > 0 ? 1 : 0;
            }
        }
        double porHora = traficoNormal(filas) * 3600 * (1 - datos.sloObjetivo());
        for (Episodio e : datos.episodios()) {
            if (e.objetivo().equals(servicio)) {
                r.medidas.add(medir(e, filas, puntajes, alarmas, porHora));
            }
        }
        return r;
    }

    private Medida medir(Episodio e, List<Fila> filas, Map<Long, Double> puntajes, List<Long> alarmas, double presupuesto) {
        Long alarma = alarmas.stream().filter(t -> t >= e.inicio() && t <= e.fin()).findFirst().orElse(null);
        double maximo = Double.NaN;
        double gastado = 0;
        Long sli = null;
        Long agotado = null;
        for (Fila f : filas) {
            if (f.t() < e.inicio() || f.t() > e.fin()) {
                continue;
            }
            double puntaje = puntajes.getOrDefault(f.t(), Double.NaN);
            maximo = Double.isNaN(maximo) ? puntaje : Double.isNaN(puntaje) ? maximo : Math.max(maximo, puntaje);
            gastado += f.malas() * (f.trafico() == null ? 0 : f.trafico()) * datos.paso();
            if (sli == null && f.malas() > 1 - datos.sloObjetivo()) {
                sli = f.t();
            }
            if (agotado == null && gastado > presupuesto) {
                agotado = f.t();
            }
        }
        return new Medida(e, maximo, desde(e, alarma), desde(e, sli), desde(e, agotado));
    }

    private static Long desde(Episodio e, Long t) {
        return t == null ? null : t - e.inicio();
    }

    private Episodio fallaEn(String servicio, long t) {
        return datos.episodios().stream().filter(e -> e.falla() && e.objetivo().equals(servicio) && t >= e.inicio()
                && t <= e.fin() + COLA).findFirst().orElse(null);
    }

    private double traficoNormal(List<Fila> filas) {
        return filas.stream().filter(f -> f.trafico() != null && (datos.entrenamiento().contiene(f.t())
                || datos.validacion().contiene(f.t()))).mapToDouble(Fila::trafico).average().orElse(0);
    }

    private static Lectura observar(Vigilante vigilante, Fila f) {
        Senales senales = f.senales(TRAFICO_MINIMO);
        return senales == null ? vigilante.sinLectura(Lectura.Estado.SIN_DATOS) : vigilante.observar(senales);
    }
}
