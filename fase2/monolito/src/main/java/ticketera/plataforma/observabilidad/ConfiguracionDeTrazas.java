package ticketera.plataforma.observabilidad;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ConfiguracionDeTrazas crea el SDK de OpenTelemetry con las variables estándar OTEL_* y los interceptores que abren un
 * span por cada llamada gRPC, recibida o hecha. Solo exporta trazas: las métricas siguen en /actuator/prometheus y los logs en la consola.
 */
@Configuration(proxyBeanMethods = false)
public class ConfiguracionDeTrazas {

    /** INSTRUMENTACION es el nombre con el que se registran los spans manuales del servicio */
    public static final String INSTRUMENTACION = "ticketera.monolito";

    private static final Logger LOG = LoggerFactory.getLogger(ConfiguracionDeTrazas.class);

    /** openTelemetry arma el SDK; close vacía el lote pendiente al apagar el servicio */
    @Bean(destroyMethod = "close")
    OpenTelemetrySdk openTelemetry() {
        OpenTelemetrySdk sdk = AutoConfiguredOpenTelemetrySdk.builder()
                .addPropertiesSupplier(ConfiguracionDeTrazas::valoresPorDefecto)
                .addPropertiesCustomizer(ConfiguracionDeTrazas::sinDestinoNoExporta)
                .disableShutdownHook()
                .build()
                .getOpenTelemetrySdk();
        LOG.info("Trazas configuradas con OpenTelemetry");
        return sdk;
    }

    /** tracer crea los spans manuales de negocio */
    @Bean
    Tracer tracer(OpenTelemetry openTelemetry) {
        return openTelemetry.getTracer(INSTRUMENTACION);
    }

    /** interceptorDeTrazas crea el span de servidor de cada llamada gRPC con el contexto W3C que trae la metadata */
    @Bean
    InterceptorDeTrazas interceptorDeTrazas(OpenTelemetry openTelemetry) {
        return new InterceptorDeTrazas(openTelemetry);
    }

    /** interceptorDeTrazasCliente crea el span de cliente de las llamadas a Pagos e Inventario y les pasa el traceparent */
    @Bean
    InterceptorDeTrazasCliente interceptorDeTrazasCliente(OpenTelemetry openTelemetry) {
        return new InterceptorDeTrazasCliente(openTelemetry);
    }

    /**
     * valoresPorDefecto son los valores base del servicio; las variables OTEL_* y las propiedades del sistema los
     * reemplazan. El muestreo es parent-based: una llamada que ya trae traceparent sigue la decisión de su origen.
     */
    static Map<String, String> valoresPorDefecto() {
        return Map.of(
                "otel.service.name", "monolito",
                "otel.traces.sampler", "parentbased_traceidratio",
                "otel.traces.sampler.arg", "1.0",
                "otel.metrics.exporter", "none",
                "otel.logs.exporter", "none");
    }

    /**
     * sinDestinoNoExporta apaga el exportador cuando nadie indicó adónde mandar las trazas. Sin esto, el SDK insistiría
     * contra localhost:4317 y cada apagado esperaría el plazo del exportador. Un destino incorrecto sí se respeta, para
     * que su falla quede en los logs; el envío es por lotes en otro hilo, así un collector caído no frena las llamadas.
     */
    static Map<String, String> sinDestinoNoExporta(ConfigProperties configuracion) {
        boolean conDestino = configuracion.getString("otel.exporter.otlp.endpoint") != null
                || configuracion.getString("otel.exporter.otlp.traces.endpoint") != null;
        boolean exportadorElegido = configuracion.getString("otel.traces.exporter") != null;
        if (conDestino || exportadorElegido) {
            return Map.of();
        }
        LOG.warn("Sin OTEL_EXPORTER_OTLP_ENDPOINT: las trazas se crean, pero no se exportan");
        return Map.of("otel.traces.exporter", "none");
    }
}
