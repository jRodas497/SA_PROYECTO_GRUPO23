package ticketera.plataforma.configuracion;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** IdsDeCatalogoTest compara lo que siembra el servicio con lo que dejan las migraciones de Catálogo, leídas de su carpeta */
@Testcontainers(disabledWithoutDocker = true)
class IdsDeCatalogoTest {

    /** POSTGRES es la base real de la prueba */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** MIGRACIONES_DE_CATALOGO es la carpeta de Catálogo, relativa a la del servicio; solo la usa esta prueba */
    private static final String MIGRACIONES_DE_CATALOGO =
            "filesystem:../../nucleo-plataforma/src/main/resources/db/migration/catalogo";

    /** losAsientosSembradosSonLosDeCatalogo verifica evento, asiento, zona, sección, fila y número, fila por fila */
    @Test
    void losAsientosSembradosSonLosDeCatalogo() throws SQLException {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "ids_de_catalogo", true);
        base.ejecutar("CREATE SCHEMA catalogo");
        migrarCatalogo(base);
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();

        assertThat(ModoDeSiembra.ejecutar(base.argumentos())).isZero();

        List<String> deCatalogo = base.consultar("""
                SELECT concat_ws('|', e.id, a.id, a.zona_id, a.seccion, a.fila, a.numero)
                  FROM catalogo.evento e
                  JOIN catalogo.precio_evento_zona p ON p.evento_id = e.id
                  JOIN catalogo.asiento a ON a.zona_id = p.zona_id AND a.lugar_id = e.lugar_id
                """);
        List<String> deInventario = base.consultar("""
                SELECT concat_ws('|', evento_id, asiento_id, zona_id, seccion, fila, numero)
                  FROM inventario.asientos_evento
                """);
        assertThat(deInventario).hasSize(1216).containsExactlyInAnyOrderElementsOf(deCatalogo);
    }

    /** migrarCatalogo aplica las migraciones de Catálogo y falla si la carpeta no existe */
    private static void migrarCatalogo(BaseDePrueba base) {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/"
                + base.nombre();
        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("catalogo")
                .defaultSchema("catalogo")
                .locations(MIGRACIONES_DE_CATALOGO)
                .failOnMissingLocations(true)
                .createSchemas(false)
                .load()
                .migrate();
    }
}
