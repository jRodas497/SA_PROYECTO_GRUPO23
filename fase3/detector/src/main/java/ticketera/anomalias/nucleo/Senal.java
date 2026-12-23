package ticketera.anomalias.nucleo;

/** Las tres señales que pide el enunciado, en el orden en que van dentro de cada vector. */
public enum Senal {
    LATENCIA, ERRORES, TRAFICO;

    public String etiqueta() {
        return name().toLowerCase();
    }
}
