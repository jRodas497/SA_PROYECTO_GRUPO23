package ticketera.plataforma.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;

/** FallasDeBaseDeDatosConPostgresTest provoca cada falla contra un PostgreSQL real y clasifica la excepción que llega */
@Testcontainers(disabledWithoutDocker = true)
class FallasDeBaseDeDatosConPostgresTest {

    /** POSTGRES es la base real de la prueba */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** puerto es el puerto publicado de la base */
    private static int puerto;

    /** anotarPuerto guarda el puerto publicado una vez que el contenedor arrancó */
    @BeforeAll
    static void anotarPuerto() {
        puerto = POSTGRES.getMappedPort(5432);
    }

    /** unaBaseQueRechazaLaConexionEsNoDisponible cubre el primer uso del pool sin nadie escuchando */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unaBaseQueRechazaLaConexionEsNoDisponible(boolean conTransaccion) {
        try (HikariDataSource fuente = fuente(1, 2)) {
            assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(consultar(fuente, conTransaccion, "SELECT 1"))).isTrue();
        }
    }

    /** unaBaseQueSeCaeEsNoDisponible cubre la conexión cortada en uso y el tiempo agotado del pool que le sigue */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unaBaseQueSeCaeEsNoDisponible(boolean conTransaccion) throws IOException {
        try (Intermediario via = new Intermediario(POSTGRES.getHost(), puerto);
                HikariDataSource fuente = fuente(via.puerto(), 2)) {
            JdbcClient.create(fuente).sql("SELECT 1").query().listOfRows();
            via.close();

            Throwable primera = consultar(fuente, conTransaccion, "SELECT 1");
            Throwable segunda = consultar(fuente, conTransaccion, "SELECT 1");

            assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(primera)).isTrue();
            assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(segunda)).isTrue();
        }
    }

    /** unaSesionTerminadaPorElServidorEsNoDisponible cubre el estado 57P01 que envía PostgreSQL al apagarse */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unaSesionTerminadaPorElServidorEsNoDisponible(boolean conTransaccion) {
        try (HikariDataSource fuente = fuente(puerto, 2)) {
            Throwable falla = consultar(fuente, conTransaccion, "SELECT pg_terminate_backend(pg_backend_pid())");

            assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(falla)).isTrue();
        }
    }

    /** unaBaseQueDejaDeContestarEsNoDisponible cubre una conexión del pool que ya no recibe respuesta */
    @Test
    void unaBaseQueDejaDeContestarEsNoDisponible() throws IOException, InterruptedException {
        try (Intermediario via = new Intermediario(POSTGRES.getHost(), puerto);
                HikariDataSource fuente = fuente(via.puerto(), 2)) {
            JdbcClient.create(fuente).sql("SELECT 1").query().listOfRows();
            Thread.sleep(Duration.ofMillis(700));
            via.enmudecer();

            assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(consultar(fuente, true, "SELECT 1"))).isTrue();
        }
    }

    /** unPoolSaturadoNoEsNoDisponible cubre todas las conexiones ocupadas con la base sana */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unPoolSaturadoNoEsNoDisponible(boolean conTransaccion) throws SQLException {
        try (HikariDataSource fuente = fuente(puerto, 1);
                Connection ocupada = fuente.getConnection()) {
            Throwable falla = consultar(fuente, conTransaccion, "SELECT 1");

            assertThat(falla).cause()
                    .isInstanceOf(SQLTransientConnectionException.class)
                    .hasMessageContaining("Connection is not available")
                    .hasNoCause();
            assertThat(FallasDeBaseDeDatos.esBaseNoDisponible(falla)).isFalse();
        }
    }

    /** fuente crea un pool como el del servicio, con un segundo de espera por una conexión */
    private static HikariDataSource fuente(int puertoDestino, int conexiones) {
        HikariDataSource fuente = new HikariDataSource();
        fuente.setDriverClassName("org.postgresql.Driver");
        fuente.setJdbcUrl("jdbc:postgresql://127.0.0.1:" + puertoDestino + "/" + POSTGRES.getDatabaseName());
        fuente.setUsername(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        fuente.setConnectionTimeout(1000);
        fuente.setMaximumPoolSize(conexiones);
        return fuente;
    }

    /** consultar ejecuta la sentencia con el cliente y la transacción de los adaptadores y devuelve lo que lance */
    private static Throwable consultar(HikariDataSource fuente, boolean conTransaccion, String sql) {
        JdbcClient jdbc = JdbcClient.create(fuente);
        if (!conTransaccion) {
            return catchThrowable(() -> jdbc.sql(sql).query().listOfRows());
        }
        TransaccionesJdbc transacciones = new TransaccionesJdbc(new DataSourceTransactionManager(fuente));
        return catchThrowable(() -> transacciones.ejecutar(() -> jdbc.sql(sql).query().listOfRows()));
    }

    /** Intermediario reenvía TCP hacia la base para poder cortar o enmudecer la conexión sin tocar el contenedor */
    private static final class Intermediario implements AutoCloseable {

        /** escucha acepta las conexiones del pool */
        private final ServerSocket escucha;

        /** abiertos guarda los sockets de ambos lados para poder cerrarlos */
        private final List<Socket> abiertos = new CopyOnWriteArrayList<>();

        /** mudo indica que se descartan los bytes en ambos sentidos */
        private volatile boolean mudo;

        /** Intermediario empieza a reenviar desde un puerto libre hacia el destino */
        Intermediario(String host, int puertoDestino) throws IOException {
            escucha = new ServerSocket(0);
            Thread.ofVirtual().start(() -> aceptar(host, puertoDestino));
        }

        /** puerto devuelve el puerto local en el que escucha */
        int puerto() {
            return escucha.getLocalPort();
        }

        /** enmudecer mantiene las conexiones abiertas pero deja de entregar datos */
        void enmudecer() {
            mudo = true;
        }

        /** close deja de aceptar y corta las conexiones abiertas */
        @Override
        public void close() throws IOException {
            escucha.close();
            for (Socket socket : abiertos) {
                socket.close();
            }
        }

        /** aceptar une cada conexión entrante con una nueva hacia la base hasta que se cierre la escucha */
        private void aceptar(String host, int puertoDestino) {
            try {
                while (true) {
                    Socket cliente = escucha.accept();
                    Socket base = new Socket(host, puertoDestino);
                    abiertos.add(cliente);
                    abiertos.add(base);
                    Thread.ofVirtual().start(() -> copiar(cliente, base));
                    Thread.ofVirtual().start(() -> copiar(base, cliente));
                }
            } catch (IOException escuchaCerrada) {
                return;
            }
        }

        /** copiar pasa los bytes de un socket al otro y cierra el destino cuando el origen termina */
        private void copiar(Socket origen, Socket destino) {
            byte[] tramo = new byte[8192];
            try (destino) {
                int leidos;
                while ((leidos = origen.getInputStream().read(tramo)) >= 0) {
                    if (!mudo) {
                        destino.getOutputStream().write(tramo, 0, leidos);
                    }
                }
            } catch (IOException cortado) {
                return;
            }
        }
    }
}
