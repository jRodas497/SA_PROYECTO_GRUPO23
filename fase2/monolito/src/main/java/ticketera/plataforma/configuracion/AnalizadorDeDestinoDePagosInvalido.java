package ticketera.plataforma.configuracion;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** AnalizadorDeDestinoDePagosInvalido presenta el destino de Pagos desconocido con descripción y acción claras */
public final class AnalizadorDeDestinoDePagosInvalido
        extends AbstractFailureAnalyzer<DestinoDePagosInvalidoException> {

    /** analyze arma la descripción con el valor recibido y la acción que debe hacer quien arranca la aplicación */
    @Override
    protected FailureAnalysis analyze(Throwable raiz, DestinoDePagosInvalidoException causa) {
        return new FailureAnalysis(
                causa.getMessage(),
                "Corrija TICKETERA_PAGOS_DESTINO o quítela para usar en-proceso, y vuelva a arrancar.",
                causa);
    }
}
