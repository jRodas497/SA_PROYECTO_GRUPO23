package ticketera.plataforma.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

/** PoolAgotadoTest comprueba qué causas se consideran un pool que no entregó conexión con la base sana */
class PoolAgotadoTest {

    /** elTiempoAgotadoDelPoolEsPoolAgotado verifica la excepción de Hikari sin envoltura */
    @Test
    void elTiempoAgotadoDelPoolEsPoolAgotado() {
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(poolAgotado())).isTrue();
    }

    /** envueltoPorSpringSigueSiendoPoolAgotado cubre la lectura sin transacción y la escritura con transacción */
    @Test
    void envueltoPorSpringSigueSiendoPoolAgotado() {
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(
                new CannotGetJdbcConnectionException("sin conexión", poolAgotado()))).isTrue();
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(
                new CannotCreateTransactionException("sin transacción", poolAgotado()))).isTrue();
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(new IllegalStateException(new RuntimeException(poolAgotado()))))
                .isTrue();
    }

    /** unPoolConLaBaseCaidaNoEsPoolAgotado verifica que la caída de la base manda sobre el pool que se agotó */
    @Test
    void unPoolConLaBaseCaidaNoEsPoolAgotado() {
        SQLTransientConnectionException agotado = new SQLTransientConnectionException("sin conexión", "08001",
                new ConnectException("Connection refused"));
        SQLTransientConnectionException sinEstado = new SQLTransientConnectionException("sin conexión",
                new ConnectException("Connection refused"));

        assertThat(FallasDeBaseDeDatos.esPoolAgotado(agotado)).isFalse();
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(sinEstado)).isFalse();
    }

    /** otrasFallasNoSonPoolAgotado cubre un error de sentencia, una transitoria distinta y una falla sin causas */
    @Test
    void otrasFallasNoSonPoolAgotado() {
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(new SQLException("duplicado", "23505"))).isFalse();
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(new SQLTransientException("serialización", "40001"))).isFalse();
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(new IllegalStateException("Connection is not available")))
                .isFalse();
        assertThat(FallasDeBaseDeDatos.esPoolAgotado(new IllegalStateException())).isFalse();
    }

    /** poolAgotado arma la excepción que lanza Hikari cuando vence el tiempo de espera de una conexión */
    private static SQLTransientConnectionException poolAgotado() {
        return new SQLTransientConnectionException("Connection is not available, request timed out after 1000ms");
    }
}
