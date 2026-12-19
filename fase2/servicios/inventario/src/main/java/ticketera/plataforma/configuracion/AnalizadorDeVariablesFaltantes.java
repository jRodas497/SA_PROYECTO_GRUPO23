package ticketera.plataforma.configuracion;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** AnalizadorDeVariablesFaltantes presenta el fallo de variables ausentes con una descripción y una acción claras */
public final class AnalizadorDeVariablesFaltantes extends AbstractFailureAnalyzer<VariablesFaltantesException> {

    /** analyze arma la descripción con las variables ausentes y la acción que debe hacer quien arranca la aplicación */
    @Override
    protected FailureAnalysis analyze(Throwable raiz, VariablesFaltantesException causa) {
        return new FailureAnalysis(
                causa.getMessage(),
                "Defina esas variables de entorno, por ejemplo cargando el archivo .env, y vuelva a arrancar.",
                causa);
    }
}
