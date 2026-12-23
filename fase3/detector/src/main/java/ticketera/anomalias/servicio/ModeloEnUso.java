package ticketera.anomalias.servicio;

import java.io.IOException;
import java.io.InputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ticketera.anomalias.mlflow.Mlflow;
import ticketera.anomalias.nucleo.Modelo;
import ticketera.anomalias.nucleo.ModeloJson;

/**
 * El modelo con el que arranca el detector y de dónde salió.
 *
 * @param version número de versión en MLflow, o «empaquetado»
 */
public record ModeloEnUso(Modelo modelo, String version) {

    static final String ARCHIVO = "modelo/modelo.json";
    private static final Logger REGISTRO = LoggerFactory.getLogger(ModeloEnUso.class);

    /**
     * Prefiere la versión con alias en MLflow. MLflow no puede ser un requisito para detectar: si no responde o no tiene
     * el modelo, se usa el que viene en la imagen, y la métrica ticketera_anomalia_modelo lo deja a la vista.
     */
    static ModeloEnUso cargar(Propiedades p) throws IOException {
        if (p.mlflow() != null && !p.mlflow().isBlank()) {
            try {
                Mlflow.VersionDescargada descargada = new Mlflow(p.mlflow()).descargar(p.modelo(), p.alias(), ARCHIVO);
                ModeloEnUso enUso = new ModeloEnUso(ModeloJson.leer(descargada.contenido()), descargada.version());
                REGISTRO.info("Modelo {} versión {} cargado de MLflow", p.modelo(), enUso.version());
                return enUso;
            } catch (RuntimeException e) {
                REGISTRO.warn("Se usa el modelo empaquetado: no se pudo cargar {}@{} de MLflow. {}", p.modelo(), p.alias(),
                        e.getMessage());
            }
        }
        try (InputStream archivo = ModeloEnUso.class.getResourceAsStream("/" + ARCHIVO)) {
            return new ModeloEnUso(ModeloJson.leer(archivo.readAllBytes()), "empaquetado");
        }
    }

    @Configuration
    static class Carga {
        @Bean
        ModeloEnUso modeloEnUso(Propiedades p) throws IOException {
            return cargar(p);
        }
    }
}
