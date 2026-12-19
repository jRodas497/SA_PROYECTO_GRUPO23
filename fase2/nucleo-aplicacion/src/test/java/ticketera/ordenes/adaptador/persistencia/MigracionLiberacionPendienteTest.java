package ticketera.ordenes.adaptador.persistencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** MigracionLiberacionPendienteTest aplica la migración de la bandera sobre una base que ya tiene órdenes */
class MigracionLiberacionPendienteTest {

    /** laMigracionAplicaSobreFilasExistentesSinMarcarNingunaComoPendiente verifica el valor por omisión y el CHECK */
    @Test
    void laMigracionAplicaSobreFilasExistentesSinMarcarNingunaComoPendiente() {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.7-alpine")) {
            postgres.start();
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(postgres.getJdbcUrl());
            config.setUsername(postgres.getUsername());
            config.setPassword(postgres.getPassword());
            config.setMaximumPoolSize(2);
            try (HikariDataSource datos = new HikariDataSource(config)) {
                JdbcClient jdbc = JdbcClient.create(datos);
                jdbc.sql("CREATE SCHEMA ordenes").update();
                migrar(datos, "2");
                for (String estado : List.of("PENDIENTE_PAGO", "RECHAZADA", "COMPLETADA")) {
                    insertar(jdbc, estado);
                }

                migrar(datos, "latest");

                assertEquals(3, jdbc.sql("SELECT count(*) FROM ordenes.ordenes WHERE NOT liberacion_pendiente")
                        .query(Long.class).single());
                assertFalse(jdbc.sql("SELECT bool_or(liberacion_pendiente) FROM ordenes.ordenes")
                        .query(Boolean.class).single());
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.sql(
                        "UPDATE ordenes.ordenes SET liberacion_pendiente = true WHERE estado = 'COMPLETADA'").update());
            }
        }
    }

    /** migrar aplica las migraciones de Órdenes hasta la versión indicada, con la configuración del monolito */
    private static void migrar(HikariDataSource datos, String objetivo) {
        Flyway.configure()
                .dataSource(datos)
                .schemas("ordenes")
                .defaultSchema("ordenes")
                .table("flyway_schema_history")
                .locations("classpath:db/migration/ordenes")
                .createSchemas(false)
                .target(objetivo)
                .load()
                .migrate();
    }

    /** insertar guarda una orden de prueba en el estado indicado, con boleto si está COMPLETADA */
    private static void insertar(JdbcClient jdbc, String estado) {
        jdbc.sql("INSERT INTO ordenes.ordenes (orden_id, reserva_id, comprador_id, clave_idempotencia, evento_id,"
                        + " asiento_id, moneda, total_centavos, estado, reserva_expira_en, creada_en, actualizada_en,"
                        + " boleto_id) VALUES (?, ?, 'c', 'k', 'e', 'a', 'GTQ', 100, ?, now(), now(), now(), ?)")
                .params(UUID.randomUUID(), UUID.randomUUID(), estado, "COMPLETADA".equals(estado) ? "b" : null)
                .update();
    }
}
