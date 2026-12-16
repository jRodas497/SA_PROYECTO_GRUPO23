package ticketera.plataforma.outbox;

/** FalloDeEnvio indica que el broker o el registro de esquemas no aceptaron el evento y se puede reintentar */
public class FalloDeEnvio extends RuntimeException {

    /** FalloDeEnvio resume la causa y la conserva para diagnóstico */
    public FalloDeEnvio(Throwable causa) {
        super(describir(causa), causa);
    }

    /** describir junta el tipo y el mensaje de la falla con los de su causa original */
    private static String describir(Throwable falla) {
        Throwable raiz = falla;
        while (raiz.getCause() != null && raiz.getCause() != raiz) {
            raiz = raiz.getCause();
        }
        String texto = falla.getClass().getSimpleName() + ": " + falla.getMessage();
        return raiz == falla ? texto : texto + " (causa: " + raiz.getClass().getSimpleName() + ": " + raiz.getMessage() + ")";
    }
}
