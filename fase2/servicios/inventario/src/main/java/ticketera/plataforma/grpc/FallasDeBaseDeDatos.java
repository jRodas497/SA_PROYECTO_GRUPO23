package ticketera.plataforma.grpc;

import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.springframework.transaction.TransactionSystemException;

/** FallasDeBaseDeDatos distingue una base que no responde y un pool sin conexiones libres de cualquier otra falla */
public final class FallasDeBaseDeDatos {

    /** CLASE_DE_CONEXION es el prefijo de los SQLState de una conexión que no se pudo abrir o que se perdió */
    private static final String CLASE_DE_CONEXION = "08";

    /** CLASE_DE_APAGADO es el prefijo de los SQLState de un servidor que se apaga, se recupera o está arrancando */
    private static final String CLASE_DE_APAGADO = "57P";

    /** FallasDeBaseDeDatos es privado porque la clase solo tiene métodos estáticos */
    private FallasDeBaseDeDatos() {
    }

    /** esBaseNoDisponible recorre las causas de la falla y, si falló un rollback, también las de la excepción que lo provocó */
    public static boolean esBaseNoDisponible(Throwable falla) {
        for (Throwable causa = falla; causa != null; causa = causa.getCause()) {
            if (causa instanceof ConnectException) {
                return true;
            }
            if (causa instanceof SQLException sql && indicaCaida(sql.getSQLState())) {
                return true;
            }
            if (causa instanceof TransactionSystemException transaccion
                    && esBaseNoDisponible(transaccion.getApplicationException())) {
                return true;
            }
        }
        return false;
    }

    /**
     * esPoolAgotado dice si la falla viene de que el pool no entregó una conexión a tiempo con la base sana; si entre
     * las causas hay una base que no responde, esa explicación manda y el pool no se considera agotado
     */
    public static boolean esPoolAgotado(Throwable falla) {
        if (esBaseNoDisponible(falla)) {
            return false;
        }
        for (Throwable causa = falla; causa != null; causa = causa.getCause()) {
            if (causa instanceof SQLTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    /** indicaCaida dice si el SQLState corresponde a una conexión perdida o a un servidor que no atiende */
    private static boolean indicaCaida(String estado) {
        return estado != null && (estado.startsWith(CLASE_DE_CONEXION) || estado.startsWith(CLASE_DE_APAGADO));
    }
}
