package ticketera.plataforma.configuracion;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** AnalizadorDeDestinoInvalido presenta el destino de Inventario desconocido con una descripción y una acción claras */
public final class AnalizadorDeDestinoInvalido
        extends AbstractFailureAnalyzer<DestinoDeInventarioInvalidoException> {

    /** analyze arma la descripción con el valor recibido y la acción que debe hacer quien arranca la aplicación */
    @Override
    protected FailureAnalysis analyze(Throwable raiz, DestinoDeInventarioInvalidoException causa) {
        return new FailureAnalysis(
                causa.getMessage(),
                "Corrija TICKETERA_INVENTARIO_DESTINO o quítela para usar en-proceso, y vuelva a arrancar.",
                causa);
    }
}
