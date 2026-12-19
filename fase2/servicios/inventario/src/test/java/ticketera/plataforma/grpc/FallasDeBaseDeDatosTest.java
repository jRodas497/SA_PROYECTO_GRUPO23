package ticketera.plataforma.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.TransactionSystemException;

/** FallasDeBaseDeDatosTest comprueba qué causas se consideran una base que no responde */
class FallasDeBaseDeDatosTest {

    /** unSqlStateDeConexionOApagadoEsBaseNoDisponible cubre las clases 08 y 57P, también envueltas en otra excepción */
    @ParameterizedTest
    @ValueSource(strings = {"08001", "08003", "08006", "57P01", "57P02", "57P03"})
    void unSqlStateDeConexionOApagadoEsBaseNoDisponible(String estado) {
        Throwable falla = new IllegalStateException(new SQLException("falla", estado));

        assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(falla)).isTrue();
    }

    /** otroSqlStateNoEsBaseNoDisponible cubre restricciones, serialización, demasiadas conexiones y consulta cancelada */
    @ParameterizedTest
    @ValueSource(strings = {"23505", "40001", "53300", "57014", "42P01"})
    void otroSqlStateNoEsBaseNoDisponible(String estado) {
        assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(new SQLException("falla", estado))).isFalse();
    }

    /** unaConexionRechazadaEsBaseNoDisponible verifica la causa de red sin ningún SQLState */
    @Test
    void unaConexionRechazadaEsBaseNoDisponible() {
        Throwable falla = new IllegalStateException(new ConnectException("Connection refused"));

        assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(falla)).isTrue();
    }

    /** elTextoDelMensajeNoDecide verifica que solo cuentan el tipo de la causa y su SQLState */
    @Test
    void elTextoDelMensajeNoDecide() {
        Throwable falla = new IllegalStateException("Connection refused");

        assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(falla)).isFalse();
    }

    /** unPoolSaturadoNoEsBaseNoDisponible verifica el tiempo agotado del pool, que llega sin SQLState ni causa */
    @Test
    void unPoolSaturadoNoEsBaseNoDisponible() {
        Throwable falla = new IllegalStateException(new SQLTransientConnectionException("Connection is not available"));

        assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(falla)).isFalse();
    }

    /** unRollbackFallidoSeDecidePorLaExcepcionQueLoProvoco verifica la causa que solo queda en applicationException */
    @Test
    void unRollbackFallidoSeDecidePorLaExcepcionQueLoProvoco() {
        TransactionSystemException falla =
                new TransactionSystemException("JDBC rollback failed", new SQLException("Connection is closed"));
        falla.initApplicationException(new IllegalStateException(new SQLException("se perdió", "08006")));

        assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(falla)).isTrue();
    }
}
