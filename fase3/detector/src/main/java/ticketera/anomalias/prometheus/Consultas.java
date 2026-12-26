package ticketera.anomalias.prometheus;

/**
 * Las consultas PromQL del detector sobre las métricas RED que ya exponen los servicios (Fase 2, acuerdos-infra). La
 * captura de datos y el servicio usan las mismas: un modelo calibrado con otras no serviría.
 *
 * @param servicios expresión regular de la etiqueta {@code servicio}
 * @param ventana   ventana de rate(). Con scrape de 15 s, 1m junta cuatro muestras
 */
public record Consultas(String servicios, String ventana) {

    /** Fallas del servidor. NOT_FOUND, FAILED_PRECONDITION y similares son respuestas de negocio. */
    private static final String CODIGOS = "Internal|Unknown|Unavailable|DeadlineExceeded|DataLoss|ResourceExhausted";

    public Consultas {
        if (!servicios.matches("[a-z0-9|-]+") || !ventana.matches("[0-9]+[sm]")) {
            throw new IllegalArgumentException("Servicios o ventana no válidos");
        }
    }

    public String trafico() {
        return "sum by (servicio) (rate(grpc_server_handled_total{%s}[%s]))".formatted(filtro(), ventana);
    }

    public String errores() {
        // El «or» da cero cuando todavía no existe ninguna serie con error
        return "(sum by (servicio) (rate(grpc_server_handled_total{%s,grpc_code=~\"%s\"}[%s])) or 0 * %s) / (%s > 0)"
                .formatted(filtro(), CODIGOS, ventana, trafico(), trafico());
    }

    public String latencia() {
        return "histogram_quantile(0.95, sum by (servicio, le) (rate(grpc_server_handling_seconds_bucket{%s}[%s])))"
                .formatted(filtro(), ventana);
    }

    /** Proporción de llamadas más lentas que el límite, que debe ser uno de los cortes del histograma. Solo para calibrar. */
    public String lentas(String limite) {
        String total = "sum by (servicio) (rate(grpc_server_handling_seconds_count{%s}[%s]))".formatted(filtro(), ventana);
        return "1 - sum by (servicio) (rate(grpc_server_handling_seconds_bucket{%s,le=\"%s\"}[%s])) / (%s > 0)"
                .formatted(filtro(), limite, ventana, total);
    }

    /** Las sondas de salud son llamadas gRPC rápidas y constantes: esconderían una falla con poco tráfico. */
    private String filtro() {
        return "servicio=~\"%s\",grpc_service!~\"grpc[.].*\"".formatted(servicios);
    }
}
