package ticketera.plataforma.corte;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.ExecConfig;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import ticketera.plataforma.configuracion.BaseDePrueba;

/** CorteDeInventarioTest ejecuta los scripts del corte dentro de un PostgreSQL real, con una base de origen y otra de destino */
@Testcontainers(disabledWithoutDocker = true)
class CorteDeInventarioTest {

    /** USUARIO es el usuario con el que los scripts entran a las dos bases */
    private static final String USUARIO = "usuario_del_corte";

    /** CONTRASENA es una clave al azar, para comprobar que no aparece en ninguna salida */
    private static final String CONTRASENA = UUID.randomUUID().toString();

    /** POSTGRES es el servidor que contiene las bases y donde corren los scripts */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine")
            .withUsername(USUARIO)
            .withPassword(CONTRASENA)
            .withCopyFileToContainer(MountableFile.forHostPath("corte"), "/corte");

    /** NUMERO distingue las bases de cada prueba */
    private static final AtomicInteger NUMERO = new AtomicInteger();

    /** origen es la base de la que se copia, con datos de ejemplo */
    private BaseDePrueba origen;

    /** destino es la base a la que se copia, recién migrada */
    private BaseDePrueba destino;

    /** preparar crea y migra las dos bases y siembra el origen */
    @BeforeEach
    void preparar() throws SQLException {
        int numero = NUMERO.incrementAndGet();
        origen = baseMigrada("origen_" + numero);
        destino = baseMigrada("destino_" + numero);
        sembrar(origen);
    }

    /** copiaConservaLosDatos comprueba la equivalencia, los identificadores y los vencimientos después de copiar */
    @Test
    void copiaConservaLosDatos() throws Exception {
        ExecResult copia = copiar(Map.of());

        assertThat(copia.getExitCode()).as(copia.getStderr()).isZero();
        assertThat(copia.getStdout())
                .contains("base=" + origen.nombre(), "base=" + destino.nombre(), "copia terminada")
                .doesNotContain(USUARIO, CONTRASENA);
        assertThat(copia.getStderr()).doesNotContain(CONTRASENA);
        assertThat(equivalencia(destino)).isEqualTo(equivalencia(origen));
        assertThat(reservas(destino)).hasSize(5).isEqualTo(reservas(origen));
        assertThat(outbox(destino)).hasSize(3).isEqualTo(outbox(origen));
        assertThat(asientos(destino)).hasSize(6).isEqualTo(asientos(origen));
        assertThat(POSTGRES.execInContainer("sh", "-c", "ls -d /tmp/tmp.* 2>/dev/null | wc -l").getStdout())
                .isEqualToIgnoringWhitespace("0");
    }

    /** equivalenciaDetectaUnaDiferencia comprueba que un solo campo distinto cambia la salida */
    @Test
    void equivalenciaDetectaUnaDiferencia() throws Exception {
        assertThat(copiar(Map.of()).getExitCode()).isZero();

        destino.ejecutar("UPDATE inventario.reservas SET expires_at = expires_at + interval '1 microsecond'");

        assertThat(equivalencia(destino)).isNotEqualTo(equivalencia(origen));
    }

    /** copiaDeUnOrigenVacioTermina comprueba que tablas sin filas no se toman como un volcado incompleto */
    @Test
    void copiaDeUnOrigenVacioTermina() throws Exception {
        origen = baseMigrada("vacio_" + NUMERO.incrementAndGet());

        ExecResult copia = copiar(Map.of());

        assertThat(copia.getExitCode()).as(copia.getStderr()).isZero();
        assertThat(asientos(destino)).isEmpty();
    }

    /** copiaSeNiegaSobreUnDestinoConDatos comprueba que sin --vaciar no se toca un destino ocupado */
    @Test
    void copiaSeNiegaSobreUnDestinoConDatos() throws Exception {
        ocupar(destino);
        String antes = equivalencia(destino);

        ExecResult copia = copiar(Map.of());

        assertThat(copia.getExitCode()).isNotZero();
        assertThat(copia.getStderr()).contains("no están vacías");
        assertThat(equivalencia(destino)).isEqualTo(antes);
    }

    /** vaciarExigeElNombreDeLaBaseDestino comprueba que --vaciar solo actúa si se repite el nombre de la base */
    @Test
    void vaciarExigeElNombreDeLaBaseDestino() throws Exception {
        ocupar(destino);
        String antes = equivalencia(destino);

        ExecResult sinVariable = copiar(Map.of(), "--vaciar");
        ExecResult conOtroValor = copiar(Map.of("CORTE_CONFIRMAR_VACIAR", origen.nombre()), "--vaciar");

        assertThat(sinVariable.getExitCode()).isEqualTo(2);
        assertThat(conOtroValor.getExitCode()).isEqualTo(2);
        assertThat(conOtroValor.getStdout()).contains("base=" + destino.nombre());
        assertThat(equivalencia(destino)).isEqualTo(antes);

        ExecResult confirmada = copiar(Map.of("CORTE_CONFIRMAR_VACIAR", destino.nombre()), "--vaciar");

        assertThat(confirmada.getExitCode()).as(confirmada.getStderr()).isZero();
        assertThat(equivalencia(destino)).isEqualTo(equivalencia(origen));
    }

    /** cargaEsCompletaONinguna comprueba que una falla en la última tabla deja el destino como estaba */
    @Test
    void cargaEsCompletaONinguna() throws Exception {
        destino.ejecutar("ALTER TABLE inventario.outbox ADD CONSTRAINT falla_a_proposito CHECK (tipo_evento = 'nada')");

        ExecResult copia = copiar(Map.of());

        assertThat(copia.getExitCode()).isNotZero();
        assertThat(copia.getStderr()).contains("falla_a_proposito");
        assertThat(asientos(destino)).isEmpty();
        assertThat(reservas(destino)).isEmpty();

        ocupar(destino, false);
        String antes = equivalencia(destino);
        ExecResult vaciando = copiar(Map.of("CORTE_CONFIRMAR_VACIAR", destino.nombre()), "--vaciar");

        assertThat(vaciando.getExitCode()).isNotZero();
        assertThat(equivalencia(destino)).isEqualTo(antes);
    }

    /** copiaExigeLasVariablesYLosArgumentos comprueba los errores de uso, que no llegan a conectarse */
    @Test
    void copiaExigeLasVariablesYLosArgumentos() throws Exception {
        ExecResult sinContrasena = copiar(Map.of("CORTE_DESTINO_CONTRASENA", ""));
        ExecResult argumentoRaro = copiar(Map.of(), "--borrar");

        assertThat(sinContrasena.getExitCode()).isEqualTo(2);
        assertThat(sinContrasena.getStderr()).contains("CORTE_DESTINO_CONTRASENA");
        assertThat(argumentoRaro.getExitCode()).isEqualTo(2);
        assertThat(asientos(destino)).isEmpty();
    }

    /** pausaImpideEscribirYReanudarLoRestaura comprueba el bloqueo de las dos tablas y que la outbox sigue libre */
    @Test
    void pausaImpideEscribirYReanudarLoRestaura() throws Exception {
        List<String> escrituras = List.of(
                "INSERT INTO inventario.asientos_evento SELECT gen_random_uuid(), asiento_id, zona_id, seccion, fila,"
                        + " numero, 'DISPONIBLE', NULL, version FROM inventario.asientos_evento LIMIT 1",
                "UPDATE inventario.asientos_evento SET version = version + 1",
                "DELETE FROM inventario.asientos_evento WHERE false",
                "TRUNCATE inventario.asientos_evento CASCADE",
                "INSERT INTO inventario.reservas SELECT gen_random_uuid(), comprador_id, gen_random_uuid(), evento_id,"
                        + " asiento_id, zona_id, 'LIBERADA', creada_en, expires_at, NULL, actualizada_en"
                        + " FROM inventario.reservas LIMIT 1",
                "UPDATE inventario.reservas SET actualizada_en = now()",
                "DELETE FROM inventario.reservas WHERE false",
                "TRUNCATE inventario.reservas CASCADE");
        String antes = equivalencia(origen);

        assertExitoso(psql(origen, "pausar_escrituras.sql"));
        assertExitoso(psql(origen, "pausar_escrituras.sql"));

        for (String escritura : escrituras) {
            assertThatThrownBy(() -> origen.ejecutar(escritura))
                    .as(escritura)
                    .hasMessageContaining("las escrituras de " + tabla(escritura) + " están pausadas por el corte");
        }
        assertThat(equivalencia(origen)).isEqualTo(antes);

        origen.ejecutar("UPDATE inventario.outbox SET intentos = intentos + 1, ultimo_error = 'sin broker'"
                + " WHERE publicado_en IS NULL");
        origen.ejecutar("UPDATE inventario.outbox SET publicado_en = now() WHERE publicado_en IS NULL");
        assertThat(origen.consultar("SELECT count(*) FROM inventario.outbox WHERE publicado_en IS NULL"))
                .containsExactly("0");

        assertExitoso(psql(origen, "reanudar_escrituras.sql"));
        assertExitoso(psql(origen, "reanudar_escrituras.sql"));

        for (String escritura : escrituras.subList(0, 3)) {
            origen.ejecutar(escritura);
        }
        origen.ejecutar("UPDATE inventario.reservas SET actualizada_en = now()");
    }

    /** esperaTerminaCuandoSePublicaLoPendiente comprueba que la consulta aguarda hasta que la fila queda publicada */
    @Test
    void esperaTerminaCuandoSePublicaLoPendiente() throws Exception {
        CompletableFuture<Void> publicador = CompletableFuture.runAsync(
                () -> {
                    try {
                        origen.ejecutar("UPDATE inventario.outbox SET publicado_en = now()"
                                + " WHERE publicado_en IS NULL AND ultimo_error IS NULL");
                    } catch (SQLException falla) {
                        throw new IllegalStateException(falla);
                    }
                },
                CompletableFuture.delayedExecutor(3, TimeUnit.SECONDS));

        ExecResult espera = psql(origen, "filas_publicables.sql", Map.of("CORTE_ESPERA_MAXIMA_S", "30"));

        publicador.get(30, TimeUnit.SECONDS);
        assertExitoso(espera);
        assertThat(espera.getStdout()).contains("no quedan filas publicables");
    }

    /** esperaNoCuentaLasAbandonadas comprueba el límite de espera y la condición de fila publicable */
    @Test
    void esperaNoCuentaLasAbandonadas() throws Exception {
        ExecResult conPendiente = psql(origen, "filas_publicables.sql", Map.of("CORTE_ESPERA_MAXIMA_S", "2"));
        assertThat(conPendiente.getExitCode()).isNotZero();
        assertThat(conPendiente.getStderr()).contains("quedan 1 filas publicables");

        origen.ejecutar("UPDATE inventario.outbox SET publicado_en = now()"
                + " WHERE publicado_en IS NULL AND ultimo_error IS NULL");
        assertExitoso(psql(origen, "filas_publicables.sql", Map.of("CORTE_ESPERA_MAXIMA_S", "0")));

        origen.ejecutar("UPDATE inventario.outbox SET intentos = 3 WHERE publicado_en IS NULL");
        ExecResult conElMaximoPorDefecto =
                psql(origen, "filas_publicables.sql", Map.of("CORTE_ESPERA_MAXIMA_S", "0"));
        ExecResult conMaximoTres = psql(origen, "filas_publicables.sql",
                Map.of("CORTE_ESPERA_MAXIMA_S", "0", "TICKETERA_EVENTOS_MAXIMO_INTENTOS", "3"));

        assertThat(conElMaximoPorDefecto.getExitCode()).isNotZero();
        assertExitoso(conMaximoTres);
    }

    /** tabla devuelve el nombre de la primera tabla de Inventario que menciona una sentencia */
    private static String tabla(String sentencia) {
        return sentencia.split("inventario\\.")[1].split(" ")[0];
    }

    /** baseMigrada crea una base lógica y le aplica la migración del servicio */
    private static BaseDePrueba baseMigrada(String nombre) throws SQLException {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, nombre, true);
        Flyway.configure()
                .dataSource(
                        "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + nombre,
                        USUARIO, CONTRASENA)
                .schemas("inventario")
                .defaultSchema("inventario")
                .table("flyway_schema_history")
                .locations("classpath:db/migration/inventario")
                .createSchemas(false)
                .load()
                .migrate();
        return base;
    }

    /** sembrar deja asientos libres, reservados y vendidos, sus reservas y filas de la outbox en los tres casos */
    private static void sembrar(BaseDePrueba base) throws SQLException {
        base.ejecutar("""
                INSERT INTO inventario.asientos_evento
                    (evento_id, asiento_id, zona_id, seccion, fila, numero, estado)
                SELECT '00000000-0000-0000-0000-0000000000e1', ('00000000-0000-0000-0000-00000000000' || n)::uuid,
                       '00000000-0000-0000-0000-0000000000a1', 'Sección Ñ \\ "VIP"', 'A', n, 'DISPONIBLE'
                FROM generate_series(1, 6) n""");
        reservar(base, 2, "ACTIVA", "now()", "now() + interval '10 minutes'", "NULL");
        reservar(base, 3, "ACTIVA", "now() - interval '20 minutes'", "now() - interval '10 minutes'", "NULL");
        reservar(base, 4, "CONFIRMADA", "now()", "now() + interval '10 minutes'", "gen_random_uuid()");
        reservar(base, 5, "LIBERADA", "now()", "now() + interval '10 minutes'", "NULL");
        reservar(base, 6, "EXPIRADA", "now() - interval '1 hour'", "now() - interval '50 minutes'", "NULL");
        base.ejecutar("""
                UPDATE inventario.asientos_evento a
                SET estado = CASE r.estado WHEN 'ACTIVA' THEN 'RESERVADO' ELSE 'VENDIDO' END,
                    reserva_id = r.reserva_id, version = a.version + 1
                FROM inventario.reservas r
                WHERE r.asiento_id = a.asiento_id AND r.estado IN ('ACTIVA', 'CONFIRMADA')""");
        fila(base, "now()", "1", "NULL");
        fila(base, "NULL", "0", "NULL");
        fila(base, "NULL", "20", "'Error permanente: el contenido no cumple el esquema'");
    }

    /** reservar inserta una reserva sobre el asiento indicado */
    private static void reservar(
            BaseDePrueba base, int asiento, String estado, String creada, String vence, String orden)
            throws SQLException {
        base.ejecutar("INSERT INTO inventario.reservas (reserva_id, comprador_id, request_id, evento_id, asiento_id,"
                + " zona_id, estado, creada_en, expires_at, orden_id, actualizada_en)"
                + " SELECT gen_random_uuid(), 'comprador-" + asiento + "', gen_random_uuid(), evento_id, asiento_id,"
                + " zona_id, '" + estado + "', " + creada + ", " + vence + ", " + orden + ", " + creada
                + " FROM inventario.asientos_evento WHERE numero = " + asiento);
    }

    /** fila inserta una fila de la outbox, con texto que obliga a escapar al copiarla */
    private static void fila(BaseDePrueba base, String publicado, String intentos, String error)
            throws SQLException {
        base.ejecutar("INSERT INTO inventario.outbox (id, tipo_evento, topico, clave, payload, correlation_id,"
                + " creado_en, publicado_en, intentos, ultimo_error) VALUES (gen_random_uuid(), 'AsientoReservado',"
                + " 'ticketera.inventario.asiento-reservado', 'clave\ttabulada',"
                + " '{\"texto\": \"línea uno\\nlínea dos \\\\ fin\"}', gen_random_uuid()::text, now(), "
                + publicado + ", " + intentos + ", " + error + ")");
    }

    /** ocupar deja en la base datos propios, distintos de los del origen */
    private static void ocupar(BaseDePrueba base) throws SQLException {
        ocupar(base, true);
    }

    /** ocupar inserta un asiento y, si se pide, una fila de la outbox */
    private static void ocupar(BaseDePrueba base, boolean conOutbox) throws SQLException {
        base.ejecutar("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero,"
                + " estado) VALUES (gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 'B', 'B', 1,"
                + " 'DISPONIBLE')");
        if (conOutbox) {
            fila(base, "now()", "0", "NULL");
        }
    }

    /** reservas devuelve identificadores, asiento y vencimiento de cada reserva */
    private static List<String> reservas(BaseDePrueba base) throws SQLException {
        return base.consultar("SELECT concat_ws(' ', reserva_id, asiento_id, estado, orden_id,"
                + " extract(epoch FROM expires_at)) FROM inventario.reservas ORDER BY reserva_id");
    }

    /** outbox devuelve cada fila de la outbox completa, como texto */
    private static List<String> outbox(BaseDePrueba base) throws SQLException {
        return base.consultar("SELECT concat_ws(' ', id, tipo_evento, clave, payload, intentos, ultimo_error,"
                + " extract(epoch FROM publicado_en)) FROM inventario.outbox ORDER BY id");
    }

    /** asientos devuelve cada asiento con su estado y su reserva */
    private static List<String> asientos(BaseDePrueba base) throws SQLException {
        return base.consultar("SELECT concat_ws(' ', asiento_id, seccion, estado, reserva_id, version)"
                + " FROM inventario.asientos_evento ORDER BY evento_id, asiento_id");
    }

    /** equivalencia devuelve la salida del script de equivalencia sobre una base */
    private static String equivalencia(BaseDePrueba base) throws IOException, InterruptedException {
        ExecResult resultado = psql(base, "equivalencia.sql");
        assertExitoso(resultado);
        return resultado.getStdout();
    }

    /** assertExitoso exige que el comando haya terminado bien */
    private static void assertExitoso(ExecResult resultado) {
        assertThat(resultado.getExitCode()).as(resultado.getStderr()).isZero();
    }

    /** psql corre un script SQL del corte sobre una base */
    private static ExecResult psql(BaseDePrueba base, String script) throws IOException, InterruptedException {
        return psql(base, script, Map.of());
    }

    /** psql corre un script SQL del corte sobre una base, con variables de entorno */
    private static ExecResult psql(BaseDePrueba base, String script, Map<String, String> variables)
            throws IOException, InterruptedException {
        return POSTGRES.execInContainer(ExecConfig.builder()
                .envVars(variables)
                .command(new String[] {
                    "psql", "--no-psqlrc", "--set=ON_ERROR_STOP=1", "--username=" + USUARIO,
                    "--dbname=" + base.nombre(), "--file=/corte/" + script
                })
                .build());
    }

    /** copiar ejecuta el script de copia por la red del contenedor, donde la clave sí se comprueba */
    private ExecResult copiar(Map<String, String> extras, String... argumentos)
            throws IOException, InterruptedException {
        String host = POSTGRES.execInContainer("hostname").getStdout().trim();
        Map<String, String> variables = new HashMap<>();
        for (Map.Entry<String, BaseDePrueba> lado : Map.of("ORIGEN", origen, "DESTINO", destino).entrySet()) {
            variables.put("CORTE_" + lado.getKey() + "_HOST", host);
            variables.put("CORTE_" + lado.getKey() + "_BASE", lado.getValue().nombre());
            variables.put("CORTE_" + lado.getKey() + "_USUARIO", USUARIO);
            variables.put("CORTE_" + lado.getKey() + "_CONTRASENA", CONTRASENA);
        }
        variables.putAll(extras);
        List<String> comando = new ArrayList<>(List.of("sh", "/corte/copiar_inventario.sh"));
        comando.addAll(List.of(argumentos));
        return POSTGRES.execInContainer(ExecConfig.builder()
                .envVars(variables)
                .command(comando.toArray(String[]::new))
                .build());
    }
}
