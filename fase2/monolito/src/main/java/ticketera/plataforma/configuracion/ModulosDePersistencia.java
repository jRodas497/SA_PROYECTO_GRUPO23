package ticketera.plataforma.configuracion;

import java.util.List;

/** ModulosDePersistencia lista en un solo lugar los módulos que tienen esquema propio en PostgreSQL */
public final class ModulosDePersistencia {

    /** NOMBRES contiene el nombre de cada módulo, que coincide con su esquema y con su carpeta de migraciones */
    public static final List<String> NOMBRES =
            List.of("catalogo", "inventario", "ordenes", "pagos", "notificaciones");

    /** ModulosDePersistencia impide crear instancias porque solo expone miembros estáticos */
    private ModulosDePersistencia() {
    }

    /** de devuelve los módulos cuyo esquema usa este proceso con el destino recibido; con grpc, Inventario queda fuera */
    public static List<String> de(DestinoDeInventario destino) {
        return NOMBRES.stream()
                .filter(modulo -> destino == DestinoDeInventario.EN_PROCESO || !modulo.equals("inventario"))
                .toList();
    }
}
