package ticketera.plataforma.auditoria;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Auditoria prepara la base de las pruebas de auditoría y corre el mismo archivo SQL que se usa a mano */
final class Auditoria {

    /** ARCHIVO es la auditoría de sobreventa, relativa a la carpeta del servicio */
    private static final Path ARCHIVO = Path.of("auditoria", "auditoria_sobreventa.sql");

    /** Auditoria impide crear instancias porque solo tiene operaciones estáticas */
    private Auditoria() {
    }

    /** migrada abre un pool sobre el contenedor, crea el esquema como la plataforma y aplica las migraciones */
    static HikariDataSource migrada(PostgreSQLContainer postgres, int conexiones) {
        HikariConfig configuracion = new HikariConfig();
        configuracion.setJdbcUrl(postgres.getJdbcUrl());
        configuracion.setUsername(postgres.getUsername());
        configuracion.setPassword(postgres.getPassword());
        configuracion.setMaximumPoolSize(conexiones);
        HikariDataSource fuente = new HikariDataSource(configuracion);
        JdbcClient.create(fuente).sql("CREATE SCHEMA inventario").update();
        Flyway.configure()
                .dataSource(fuente)
                .schemas("inventario")
                .defaultSchema("inventario")
                .table("flyway_schema_history")
                .locations("classpath:db/migration/inventario")
                .createSchemas(false)
                .load()
                .migrate();
        return fuente;
    }

    /** filas ejecuta la auditoría en la conexión recibida y devuelve cada hallazgo como problema y asiento */
    static List<String> filas(Connection conexion) throws SQLException, IOException {
        try (Statement sentencia = conexion.createStatement();
                ResultSet resultado = sentencia.executeQuery(Files.readString(ARCHIVO))) {
            List<String> filas = new ArrayList<>();
            while (resultado.next()) {
                filas.add(resultado.getString("problema") + " " + resultado.getString("asiento_id"));
            }
            return filas;
        }
    }
}
