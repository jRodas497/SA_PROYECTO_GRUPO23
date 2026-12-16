package ticketera.ordenes.auditoria;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import ticketera.plataforma.configuracion.MigracionesPorModulo;

/** AuditoriaDeOrdenesTest mete cada error a propósito, dentro de una transacción que se deshace, y exige que aparezca */
@Testcontainers(disabledWithoutDocker = true)
class AuditoriaDeOrdenesTest {

    /** ARCHIVO es la auditoría de Órdenes, relativa a la carpeta del monolito */
    private static final Path ARCHIVO = Path.of("auditoria", "auditoria_ordenes.sql");

    /** POSTGRES es la base real, con una copia de la auditoría para correrla también con psql */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath(ARCHIVO), "/auditoria_ordenes.sql");

    /** EVENTO es el evento que se audita contra su capacidad */
    private static final String EVENTO = "96c49eac-1aa8-4494-b853-af2c516d5aad";

    /** OTRO_EVENTO repite ids de asiento sin que sea un error */
    private static final String OTRO_EVENTO = "28034012-fc1d-45dd-b034-1b324758f0dc";

    /** VENDIDAS es cuántas órdenes vendidas tiene el evento en los datos sanos */
    private static final int VENDIDAS = 2;

    /** RESERVA_COMPLETADA es la reserva de la orden completada del asiento a-1 */
    private static final UUID RESERVA_COMPLETADA = UUID.randomUUID();

    /** preparar migra Órdenes y deja datos sanos, con órdenes no vendidas sobre asientos ya vendidos */
    @BeforeAll
    static void preparar() throws SQLException {
        try (Connection conexion = conectar(); Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE SCHEMA ordenes");
        }
        new MigracionesPorModulo(List.of("ordenes")).migrar(baseDeDatos());
        try (Connection conexion = conectar(); Statement sentencia = conexion.createStatement()) {
            sentencia.execute(orden(EVENTO, "a-1", "COMPLETADA", RESERVA_COMPLETADA));
            sentencia.execute(orden(EVENTO, "a-2", "PENDIENTE_BOLETO"));
            sentencia.execute(orden(EVENTO, "a-1", "EXPIRADA"));
            sentencia.execute(orden(EVENTO, "a-2", "RECHAZADA"));
            sentencia.execute(orden(EVENTO, "a-2", "COMPENSADA"));
            sentencia.execute(orden(EVENTO, "a-3", "PENDIENTE_PAGO"));
            sentencia.execute(orden(EVENTO, "a-4", "CONFIRMANDO_ASIENTO"));
            sentencia.execute(orden(OTRO_EVENTO, "a-1", "COMPLETADA"));
        }
    }

    /** losDatosSanosNoDejanFilas usa como capacidad justo lo vendido y revisa las columnas */
    @Test
    void losDatosSanosNoDejanFilas() throws Exception {
        try (Connection conexion = conectar(); Statement sentencia = conexion.createStatement()) {
            ponerParametros(sentencia, VENDIDAS);
            try (ResultSet filas = sentencia.executeQuery(Files.readString(ARCHIVO))) {
                assertEquals(
                        List.of("problema", "evento_id", "asiento_id", "detalle"),
                        List.of(filas.getMetaData().getColumnName(1), filas.getMetaData().getColumnName(2),
                                filas.getMetaData().getColumnName(3), filas.getMetaData().getColumnName(4)));
                assertEquals(false, filas.next());
            }
        }
    }

    /** masVendidasQueLaCapacidadAparecen vende un asiento más de los que caben */
    @Test
    void masVendidasQueLaCapacidadAparecen() throws Exception {
        assertEquals(List.of("SOBRE_CAPACIDAD " + EVENTO + " null vendidas 3 de 2"),
                auditarDespuesDe(VENDIDAS, orden(EVENTO, "a-5", "COMPLETADA")));
    }

    /** dosOrdenesVendidasDelMismoAsientoAparecen no necesita quitar nada, porque el esquema lo permite */
    @Test
    void dosOrdenesVendidasDelMismoAsientoAparecen() throws Exception {
        List<String> filas = auditarDespuesDe(10, orden(EVENTO, "a-2", "COMPLETADA"));

        assertEquals(1, filas.size(), filas::toString);
        assertTrue(filas.getFirst().startsWith("DOS_ORDENES_VENDIDAS " + EVENTO + " a-2 órdenes "), filas::toString);
    }

    /** unaReservaEnDosOrdenesAparece quita la restricción que lo impide y muestra las dos órdenes */
    @Test
    void unaReservaEnDosOrdenesAparece() throws Exception {
        List<String> filas = auditarDespuesDe(VENDIDAS,
                "ALTER TABLE ordenes.ordenes DROP CONSTRAINT una_orden_por_reserva",
                orden(EVENTO, "a-6", "EXPIRADA", RESERVA_COMPLETADA));

        assertEquals(2, filas.size(), filas::toString);
        assertTrue(filas.get(0).startsWith("RESERVA_REPETIDA " + EVENTO + " a-1 reserva " + RESERVA_COMPLETADA),
                filas::toString);
        assertTrue(filas.get(1).startsWith("RESERVA_REPETIDA " + EVENTO + " a-6 reserva " + RESERVA_COMPLETADA),
                filas::toString);
    }

    /** unaCompletadaSinBoletoAparece quita la restricción que lo impide y completa una orden sin boleto */
    @Test
    void unaCompletadaSinBoletoAparece() throws Exception {
        List<String> filas = auditarDespuesDe(VENDIDAS,
                "ALTER TABLE ordenes.ordenes DROP CONSTRAINT completada_con_boleto",
                "UPDATE ordenes.ordenes SET estado = 'COMPLETADA' WHERE estado = 'PENDIENTE_BOLETO'");

        assertEquals(1, filas.size(), filas::toString);
        assertTrue(filas.getFirst().startsWith("COMPLETADA_SIN_BOLETO " + EVENTO + " a-2 orden "), filas::toString);
    }

    /** sinUnParametroFallaAunqueNoHayaOrdenes vacía la tabla y prueba sin cada uno de los parámetros */
    @Test
    void sinUnParametroFallaAunqueNoHayaOrdenes() throws Exception {
        assertEquals("auditoria.evento_id", parametroReclamado());
        assertEquals("auditoria.evento_id", parametroReclamado("SET auditoria.capacidad = '1000'"));
        assertEquals("auditoria.capacidad", parametroReclamado("SET auditoria.evento_id = '" + EVENTO + "'"));
    }

    /** unParametroQueQuedoVacioTambienFalla cubre la sesión que ya lo había usado, donde PostgreSQL deja un texto vacío */
    @Test
    void unParametroQueQuedoVacioTambienFalla() throws Exception {
        try (Connection conexion = conectar(); Statement sentencia = conexion.createStatement()) {
            conexion.setAutoCommit(false);
            ponerParametros(sentencia, VENDIDAS);
            conexion.rollback();
            conexion.setAutoCommit(true);
            sentencia.execute("SET auditoria.capacidad = '1000'");

            SQLException falla = assertThrows(SQLException.class,
                    () -> sentencia.executeQuery(Files.readString(ARCHIVO)));

            assertEquals("22P02", falla.getSQLState(), falla.getMessage());
        }
    }

    /** elMismoArchivoCorreConPsql pone los parámetros con dos órdenes SET antes del archivo */
    @Test
    void elMismoArchivoCorreConPsql() throws Exception {
        ExecResult resultado = psql(
                "-c", "SET auditoria.evento_id = '" + EVENTO + "'",
                "-c", "SET auditoria.capacidad = '" + VENDIDAS + "'");

        assertEquals(0, resultado.getExitCode(), resultado.getStderr());
        assertTrue(resultado.getStdout().contains("(0 rows)"), resultado.getStdout());
    }

    /** conPsqlSinLaCapacidadTerminaConError comprueba el código de salida y el mensaje */
    @Test
    void conPsqlSinLaCapacidadTerminaConError() throws Exception {
        ExecResult resultado = psql("-c", "SET auditoria.evento_id = '" + EVENTO + "'");

        assertNotEquals(0, resultado.getExitCode(), resultado.getStdout());
        assertTrue(resultado.getStderr().contains("unrecognized configuration parameter \"auditoria.capacidad\""),
                resultado.getStderr());
    }

    /** psql corre el archivo dentro del contenedor, con las opciones previas y deteniéndose en el primer error */
    private static ExecResult psql(String... previas) throws IOException, InterruptedException {
        List<String> comando = new ArrayList<>(List.of("psql", "-X", "-v", "ON_ERROR_STOP=1",
                "-U", POSTGRES.getUsername(), "-d", POSTGRES.getDatabaseName()));
        comando.addAll(List.of(previas));
        comando.addAll(List.of("-f", "/auditoria_ordenes.sql"));
        return POSTGRES.execInContainer(comando.toArray(String[]::new));
    }

    /** parametroReclamado corre la auditoría en una sesión nueva sin órdenes y devuelve el parámetro que pide el error */
    private static String parametroReclamado(String... sentencias) throws SQLException, IOException {
        try (Connection conexion = conectar()) {
            conexion.setAutoCommit(false);
            try (Statement sentencia = conexion.createStatement()) {
                sentencia.execute("TRUNCATE ordenes.ordenes CASCADE");
                for (String sql : sentencias) {
                    sentencia.execute(sql);
                }
                SQLException falla = assertThrows(SQLException.class,
                        () -> sentencia.executeQuery(Files.readString(ARCHIVO)));
                assertEquals("42704", falla.getSQLState(), falla.getMessage());
                return falla.getMessage().split("\"")[1];
            } finally {
                conexion.rollback();
            }
        }
    }

    /** auditarDespuesDe corre las sentencias y la auditoría en una transacción, y después la deshace */
    private static List<String> auditarDespuesDe(int capacidad, String... sentencias)
            throws SQLException, IOException {
        try (Connection conexion = conectar()) {
            conexion.setAutoCommit(false);
            try (Statement sentencia = conexion.createStatement()) {
                for (String sql : sentencias) {
                    sentencia.execute(sql);
                }
                ponerParametros(sentencia, capacidad);
                try (ResultSet resultado = sentencia.executeQuery(Files.readString(ARCHIVO))) {
                    List<String> filas = new ArrayList<>();
                    while (resultado.next()) {
                        filas.add(String.join(" ", resultado.getString("problema"), resultado.getString("evento_id"),
                                String.valueOf(resultado.getString("asiento_id")), resultado.getString("detalle")));
                    }
                    return filas;
                }
            } finally {
                conexion.rollback();
            }
        }
    }

    /** ponerParametros fija en la sesión el evento auditado y su capacidad */
    private static void ponerParametros(Statement sentencia, int capacidad) throws SQLException {
        sentencia.execute("SET auditoria.evento_id = '" + EVENTO + "'");
        sentencia.execute("SET auditoria.capacidad = '" + capacidad + "'");
    }

    /** orden arma la sentencia que crea una orden con una reserva propia */
    private static String orden(String eventoId, String asientoId, String estado) {
        return orden(eventoId, asientoId, estado, UUID.randomUUID());
    }

    /** orden arma la sentencia que crea una orden con la reserva dada, con boleto solo si está completada */
    private static String orden(String eventoId, String asientoId, String estado, UUID reservaId) {
        String boleto = "COMPLETADA".equals(estado) ? "'boleto-" + UUID.randomUUID() + "'" : "NULL";
        return "INSERT INTO ordenes.ordenes (orden_id, reserva_id, comprador_id, clave_idempotencia, evento_id,"
                + " asiento_id, moneda, total_centavos, estado, reserva_expira_en, creada_en, actualizada_en,"
                + " boleto_id) VALUES (gen_random_uuid(), '" + reservaId + "', 'comprador', 'clave', '" + eventoId
                + "', '" + asientoId + "', 'GTQ', 100, '" + estado + "', now(), now(), now(), " + boleto + ")";
    }

    /** baseDeDatos crea una fuente de datos sin pool, así cada conexión es una sesión nueva */
    private static PGSimpleDataSource baseDeDatos() {
        PGSimpleDataSource fuente = new PGSimpleDataSource();
        fuente.setUrl(POSTGRES.getJdbcUrl());
        fuente.setUser(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        return fuente;
    }

    /** conectar abre una sesión nueva contra el contenedor */
    private static Connection conectar() throws SQLException {
        return baseDeDatos().getConnection();
    }
}
