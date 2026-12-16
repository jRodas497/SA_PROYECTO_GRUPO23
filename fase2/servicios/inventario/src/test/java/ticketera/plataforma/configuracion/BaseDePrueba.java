package ticketera.plataforma.configuracion;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** BaseDePrueba es una base lógica vacía dentro del contenedor, preparada como la entrega la plataforma */
public record BaseDePrueba(PostgreSQLContainer postgres, String nombre) {

    /** nueva crea la base lógica y, si se pide, el esquema inventario */
    public static BaseDePrueba nueva(PostgreSQLContainer postgres, String nombre, boolean conEsquema)
            throws SQLException {
        try (Connection conexion = DriverManager.getConnection(
                        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE DATABASE " + nombre);
        }
        BaseDePrueba base = new BaseDePrueba(postgres, nombre);
        if (conEsquema) {
            base.ejecutar("CREATE SCHEMA inventario");
        }
        return base;
    }

    /** variables devuelve las variables de entorno con las que el servicio llega a esta base */
    public Map<String, String> variables() {
        return Map.of(
                "POSTGRES_HOST", postgres.getHost(),
                "POSTGRES_PUERTO", String.valueOf(postgres.getMappedPort(5432)),
                "POSTGRES_BASE", nombre,
                "POSTGRES_USUARIO", postgres.getUsername(),
                "POSTGRES_CONTRASENA", postgres.getPassword());
    }

    /** argumentos devuelve las mismas variables como argumentos, más los extras recibidos */
    public String[] argumentos(String... extras) {
        List<String> argumentos = new ArrayList<>();
        variables().forEach((clave, valor) -> argumentos.add("--" + clave + "=" + valor));
        argumentos.addAll(List.of(extras));
        return argumentos.toArray(String[]::new);
    }

    /** ejecutar corre una sentencia sin resultado */
    public void ejecutar(String sql) throws SQLException {
        try (Connection conexion = conectar();
                Statement sentencia = conexion.createStatement()) {
            sentencia.execute(sql);
        }
    }

    /** consultar devuelve la primera columna de cada fila como texto */
    public List<String> consultar(String sql) throws SQLException {
        try (Connection conexion = conectar();
                Statement sentencia = conexion.createStatement();
                ResultSet filas = sentencia.executeQuery(sql)) {
            List<String> valores = new ArrayList<>();
            while (filas.next()) {
                valores.add(filas.getString(1));
            }
            return valores;
        }
    }

    /** tablas devuelve los nombres de las tablas del esquema inventario */
    public List<String> tablas() throws SQLException {
        return consultar("SELECT table_name FROM information_schema.tables WHERE table_schema = 'inventario'");
    }

    /** conectar abre una conexión a la base lógica */
    private Connection conectar() throws SQLException {
        String url = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/" + nombre;
        return DriverManager.getConnection(url, postgres.getUsername(), postgres.getPassword());
    }
}
