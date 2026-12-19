package ticketera.pagos.adaptador.persistencia;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Un PostgreSQL real (Testcontainers) para las pruebas JDBC de Pagos. Crea el esquema como lo hace la
 * infraestructura y aplica la migración con la misma configuración de Flyway que el monolito.
 */
final class PostgresDePrueba {

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");
    private static HikariDataSource dataSource;

    private PostgresDePrueba() {
    }

    static synchronized HikariDataSource dataSource() {
        if (dataSource == null) {
            POSTGRES.start();
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(POSTGRES.getJdbcUrl());
            config.setUsername(POSTGRES.getUsername());
            config.setPassword(POSTGRES.getPassword());
            config.setMaximumPoolSize(20);
            dataSource = new HikariDataSource(config);
            JdbcClient.create(dataSource).sql("CREATE SCHEMA IF NOT EXISTS pagos").update();
            Flyway.configure()
                    .dataSource(dataSource)
                    .schemas("pagos")
                    .defaultSchema("pagos")
                    .table("flyway_schema_history")
                    .locations("classpath:db/migration/pagos")
                    .createSchemas(false)
                    .load()
                    .migrate();
        }
        return dataSource;
    }

    static JdbcClient jdbc() {
        return JdbcClient.create(dataSource());
    }

    static TransaccionesJdbc transacciones() {
        return new TransaccionesJdbc(new DataSourceTransactionManager(dataSource()));
    }
}
