package ticketera.plataforma.configuracion;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** MigracionesPorModuloTest comprueba contra un PostgreSQL real que cada módulo se migra dentro de su propio esquema */
@Testcontainers(disabledWithoutDocker = true)
class MigracionesPorModuloTest {

    /** POSTGRES es el contenedor compartido por las pruebas, con la misma imagen que usa la infraestructura */
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** crearEsquemas crea por JDBC los esquemas de prueba, tal como lo hace el script de inicio de PostgreSQL */
    @BeforeAll
    static void crearEsquemas() throws SQLException {
        try (Connection conexion = baseDeDatos().getConnection(); Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE SCHEMA prueba");
            sentencia.execute("CREATE SCHEMA sin_migraciones");
        }
    }

    /** aplicaLaMigracionYGuardaElHistorialEnElEsquemaDelModulo verifica la tabla, la fila y la ubicación del historial */
    @Test
    void aplicaLaMigracionYGuardaElHistorialEnElEsquemaDelModulo() throws SQLException {
        new MigracionesPorModulo(List.of("prueba", "sin_migraciones")).migrar(baseDeDatos());

        assertEquals(1, contar("SELECT count(*) FROM prueba.elemento"));
        assertEquals(1, contar("SELECT count(*) FROM prueba.flyway_schema_history WHERE success"));
        assertNull(texto("SELECT to_regclass('public.flyway_schema_history')::text"));
    }

    /** noFallaSiUnModuloNoTieneMigraciones verifica que una carpeta ausente no interrumpe el arranque */
    @Test
    void noFallaSiUnModuloNoTieneMigraciones() {
        assertDoesNotThrow(() -> new MigracionesPorModulo(List.of("sin_migraciones")).migrar(baseDeDatos()));
    }

    /** repetirLaEjecucionNoDuplicaLasMigraciones verifica que un segundo arranque deja el historial igual */
    @Test
    void repetirLaEjecucionNoDuplicaLasMigraciones() throws SQLException {
        MigracionesPorModulo migraciones = new MigracionesPorModulo(List.of("prueba"));
        migraciones.migrar(baseDeDatos());
        migraciones.migrar(baseDeDatos());

        assertEquals(1, contar("SELECT count(*) FROM prueba.flyway_schema_history WHERE success"));
        assertEquals(1, contar("SELECT count(*) FROM prueba.elemento"));
    }

    /** baseDeDatos crea una fuente de datos apuntada al contenedor */
    private static PGSimpleDataSource baseDeDatos() {
        PGSimpleDataSource fuente = new PGSimpleDataSource();
        fuente.setUrl(POSTGRES.getJdbcUrl());
        fuente.setUser(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        return fuente;
    }

    /** contar ejecuta una consulta que devuelve un solo número entero */
    private static int contar(String consulta) throws SQLException {
        try (Connection conexion = baseDeDatos().getConnection();
                Statement sentencia = conexion.createStatement();
                ResultSet resultado = sentencia.executeQuery(consulta)) {
            resultado.next();
            return resultado.getInt(1);
        }
    }

    /** texto ejecuta una consulta que devuelve un solo texto, posiblemente nulo */
    private static String texto(String consulta) throws SQLException {
        try (Connection conexion = baseDeDatos().getConnection();
                Statement sentencia = conexion.createStatement();
                ResultSet resultado = sentencia.executeQuery(consulta)) {
            resultado.next();
            return resultado.getString(1);
        }
    }
}
