package ticketera.plataforma.configuracion;

import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/** MigracionesPorModulo ejecuta Flyway una vez por cada esquema de módulo con sus migraciones en db/migration/módulo */
public final class MigracionesPorModulo {

    /** UBICACION_BASE es la carpeta del classpath que contiene una subcarpeta de migraciones por módulo */
    private static final String UBICACION_BASE = "classpath:db/migration/";

    private final List<String> modulos;

    /** MigracionesPorModulo recibe los módulos a migrar y guarda una copia inmutable de la lista */
    public MigracionesPorModulo(List<String> modulos) {
        this.modulos = List.copyOf(modulos);
    }

    /** migrar recorre los módulos en orden y aplica las migraciones de cada esquema sobre la base recibida */
    public void migrar(DataSource baseDeDatos) {
        for (String modulo : modulos) {
            Flyway.configure()
                    .dataSource(baseDeDatos)
                    .schemas(modulo)
                    .defaultSchema(modulo)
                    .table("flyway_schema_history")
                    .locations(UBICACION_BASE + modulo)
                    .createSchemas(false)
                    .failOnMissingLocations(false)
                    .load()
                    .migrate();
        }
    }
}
