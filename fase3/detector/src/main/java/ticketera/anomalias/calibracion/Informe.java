package ticketera.anomalias.calibracion;

import java.util.List;
import java.util.Locale;
import ticketera.anomalias.calibracion.Calibrador.Medida;
import ticketera.anomalias.calibracion.Calibrador.Resultado;

/** Informe de la calibración en Markdown, con lo que salió bien y lo que no. */
final class Informe {

    private Informe() {
    }

    static String de(Datos datos, List<Resultado> resultados) {
        Resultado mejor = resultados.getFirst();
        var p = mejor.modelo().parametros();
        StringBuilder t = new StringBuilder("# Calibración del detector Random Cut Forest\n\n");
        t.append("Datos: **").append(datos.origen()).append("**. ").append(datos.descripcion()).append("\n\n");
        t.append("## Modelo elegido\n\n| Parámetro | Valor |\n|---|---|\n");
        fila(t, "Árboles", p.arboles());
        fila(t, "Muestra por árbol", p.muestra());
        fila(t, "Ventana", p.ventana() + " lecturas de " + datos.paso() + " s");
        fila(t, "Margen sobre lo normal", n(mejor.candidato().margen()));
        mejor.modelo().lineasBase().forEach((servicio, base) -> fila(t, "Umbral de " + servicio, n(base.umbral())));
        fila(t, "Semilla", p.semilla());
        t.append("\nSobre ").append(n(mejor.horasNormales())).append(" h de datos normales que el bosque no usó para entrenar: ")
                .append(mejor.falsasAlarmas()).append(" falsas alarmas en la parte de calibración y ")
                .append(mejor.falsasEnPrueba()).append(" en la reservada. El ").append(n(100 * mejor.normalSobreUmbral()))
                .append(" % de las lecturas sueltas pasa el umbral.\n\n");
        t.append("## Episodios\n\nSegundos desde la inyección. Alarma: ").append(Calibrador.SEGUIDAS)
                .append(" lecturas seguidas sobre el umbral. SLI: más de ").append(n(100 * (1 - datos.sloObjetivo())))
                .append(" % de llamadas malas (error o más de ").append(datos.sloSegundos())
                .append(" s). Presupuesto: se agota el de una hora.\n\n");
        t.append("| Episodio | Conjunto | Puntaje máximo | Alarma | SLI | Presupuesto | Resultado |\n|---|---|---|---|---|---|---|\n");
        for (Medida m : mejor.medidas()) {
            t.append("| ").append(m.episodio().nombre()).append(" | ").append(m.episodio().conjunto()).append(" | ")
                    .append(n(m.puntajeMaximo())).append(" | ").append(s(m.alarma())).append(" | ").append(s(m.sli()))
                    .append(" | ").append(s(m.presupuesto())).append(" | ").append(veredicto(m)).append(" |\n");
        }
        t.append("\n## Combinaciones probadas\n\nNo aparecen las que piden más lecturas de las que tiene el entrenamiento.\n\n");
        t.append("| Árboles | Muestra | Ventana | Margen | Falsas alarmas | Omitidos (calibración) | Demora media |\n");
        t.append("|---|---|---|---|---|---|---|\n");
        for (Resultado r : resultados) {
            var c = r.candidato();
            t.append("| ").append(c.arboles()).append(" | ").append(c.muestra()).append(" | ").append(c.ventana()).append(" | ")
                    .append(n(c.margen())).append(" | ").append(r.falsasAlarmas()).append(" | ")
                    .append(r.omitidos("calibracion")).append(" de ").append(r.fallas("calibracion")).append(" | ")
                    .append(n(r.demoraMedia("calibracion"))).append(" s |\n");
        }
        return t.toString();
    }

    static String veredicto(Medida m) {
        if (!m.episodio().falla()) {
            return m.alarma() == null ? "control sin alarma" : "**falsa alarma**";
        }
        if (m.alarma() == null) {
            return "**no detectado**";
        }
        if (m.presupuesto() == null) {
            return "detectado; el presupuesto no se agotó";
        }
        return m.alarma() < m.presupuesto() ? "antes de agotar el presupuesto" : "**tarde**";
    }

    private static void fila(StringBuilder t, String nombre, Object valor) {
        t.append("| ").append(nombre).append(" | ").append(valor).append(" |\n");
    }

    private static String s(Long segundos) {
        return segundos == null ? "—" : segundos + " s";
    }

    private static String n(double valor) {
        return Double.isNaN(valor) ? "—" : String.format(Locale.ROOT, "%.2f", valor);
    }
}
