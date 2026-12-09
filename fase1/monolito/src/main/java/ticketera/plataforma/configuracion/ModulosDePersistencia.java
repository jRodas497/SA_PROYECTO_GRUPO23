package ticketera.plataforma.configuracion;

import java.util.List;

/** ModulosDePersistencia lista en un solo lugar los módulos que tienen esquema propio en PostgreSQL */
public final class ModulosDePersistencia {

    /** NOMBRES contiene el nombre de cada módulo, que coincide con su esquema y con su carpeta de migraciones */
    public static final List<String> NOMBRES =
            List.of("catalogo", "inventario", "ordenes", "pagos", "notificaciones");

    /** ModulosDePersistencia impide crear instancias porque solo expone constantes */
    private ModulosDePersistencia() {
    }
}
