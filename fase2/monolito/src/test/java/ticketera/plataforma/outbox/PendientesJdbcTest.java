package ticketera.plataforma.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.notificaciones.adaptador.persistencia.OutboxJdbc;
import ticketera.notificaciones.dominio.BoletoEmitido;
import ticketera.plataforma.configuracion.MigracionesPorModulo;
import ticketera.plataforma.configuracion.ModulosDePersistencia;
import ticketera.plataforma.eventos.ConversorDeEventos;
import ticketera.plataforma.eventos.EsquemasDeEventos;

/** PendientesJdbcTest comprueba la lectura y el marcado contra un PostgreSQL real con la migración de Notificaciones */
@Testcontainers(disabledWithoutDocker = true)
class PendientesJdbcTest {

    /** POSTGRES es el contenedor compartido por las pruebas, con la misma imagen que usa la infraestructura */
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** ESQUEMA es el módulo cuya tabla se prueba */
    private static final String ESQUEMA = "notificaciones";

    private static PGSimpleDataSource fuente;
    private static JdbcClient jdbc;

    private final RelojManual reloj = new RelojManual();
    private PendientesJdbc pendientes;

    /** prepararBase crea los esquemas como el script de inicio y aplica la migración real */
    @BeforeAll
    static void prepararBase() throws SQLException {
        fuente = new PGSimpleDataSource();
        fuente.setUrl(POSTGRES.getJdbcUrl());
        fuente.setUser(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        try (Connection conexion = fuente.getConnection(); Statement sentencia = conexion.createStatement()) {
            for (String modulo : ModulosDePersistencia.NOMBRES) {
                sentencia.execute("CREATE SCHEMA " + modulo);
            }
        }
        new MigracionesPorModulo(List.of(ESQUEMA)).migrar(fuente);
        jdbc = JdbcClient.create(fuente);
    }

    /** limpiar vacía las tablas y crea un repositorio nuevo */
    @BeforeEach
    void limpiar() {
        jdbc.sql("DROP TABLE IF EXISTS ordenes.outbox").update();
        jdbc.sql("TRUNCATE notificaciones.outbox").update();
        jdbc.sql("TRUNCATE notificaciones.outbox_trazas").update();
        pendientes = new PendientesJdbc(jdbc, new JdbcTransactionManager(fuente), ModulosDePersistencia.NOMBRES,
                Duration.ofSeconds(30), reloj);
    }

    /** soloListaLosEsquemasConTablaYVuelveAMirarAlVencerElRefresco verifica que una tabla nueva aparece sin reiniciar */
    @Test
    void soloListaLosEsquemasConTablaYVuelveAMirarAlVencerElRefresco() {
        assertEquals(List.of(ESQUEMA), pendientes.esquemasConOutbox());

        jdbc.sql("CREATE TABLE ordenes.outbox (LIKE notificaciones.outbox INCLUDING ALL)").update();
        reloj.avanzar(Duration.ofSeconds(29));
        assertEquals(List.of(ESQUEMA), pendientes.esquemasConOutbox());

        reloj.avanzar(Duration.ofSeconds(1));
        assertEquals(List.of("ordenes", ESQUEMA), pendientes.esquemasConOutbox());
    }

    /** entregaLasPendientesDeLaMasAntiguaALaMasNuevaRespetandoElLote verifica el orden por creado_en */
    @Test
    void entregaLasPendientesDeLaMasAntiguaALaMasNuevaRespetandoElLote() {
        UUID reciente = insertar(10);
        UUID antigua = insertar(30);
        UUID intermedia = insertar(20);

        assertEquals(List.of(antigua, intermedia), ids(pendientes.bloquearPendientes(ESQUEMA, 2, 20)));
        assertEquals(List.of(antigua, intermedia, reciente), ids(pendientes.bloquearPendientes(ESQUEMA, 50, 20)));
        ResumenDePendientes resumen = pendientes.resumir(ESQUEMA, 20);
        assertEquals(3, resumen.cantidad());
        assertEquals(30, resumen.antiguedad().toSeconds(), 2);
    }

    /** saltaLasFilasQueOtraConexionTieneBloqueadas verifica SKIP LOCKED con dos conexiones */
    @Test
    void saltaLasFilasQueOtraConexionTieneBloqueadas() throws SQLException {
        UUID antigua = insertar(30);
        UUID reciente = insertar(10);

        try (Connection otra = fuente.getConnection(); Statement sentencia = otra.createStatement()) {
            otra.setAutoCommit(false);
            sentencia.executeQuery("SELECT id FROM notificaciones.outbox WHERE id = '" + antigua + "' FOR UPDATE");

            pendientes.enTransaccion(() ->
                    assertEquals(List.of(reciente), ids(pendientes.bloquearPendientes(ESQUEMA, 50, 20))));
            otra.rollback();
        }
        assertEquals(List.of(antigua, reciente), ids(pendientes.bloquearPendientes(ESQUEMA, 50, 20)));
    }

    /** marcaLaPublicacionYRecortaElError verifica las columnas de estado */
    @Test
    void marcaLaPublicacionYRecortaElError() {
        UUID fallida = insertar(30);
        UUID publicada = insertar(10);

        pendientes.marcarErrorTransitorio(ESQUEMA, fallida, "x".repeat(900));
        pendientes.marcarPublicado(ESQUEMA, publicada);

        assertEquals(PendientesJdbc.LARGO_DEL_ERROR, texto("ultimo_error", fallida).length());
        assertEquals("1", texto("intentos", fallida));
        assertNull(texto("publicado_en", fallida));
        assertNotNull(texto("publicado_en", publicada));
        assertEquals(List.of(fallida), ids(pendientes.bloquearPendientes(ESQUEMA, 50, 20)));
    }

    /** soloUnErrorPermanenteDejaDeEntregarLaFilaAlLlegarAlMaximo verifica la diferencia entre las dos clases de falla */
    @Test
    void soloUnErrorPermanenteDejaDeEntregarLaFilaAlLlegarAlMaximo() {
        UUID transitoria = insertar(30);
        UUID permanente = insertar(10);

        for (int intento = 0; intento < 5; intento++) {
            pendientes.marcarErrorTransitorio(ESQUEMA, transitoria, "broker caído");
        }
        assertEquals(1, pendientes.marcarErrorPermanente(ESQUEMA, permanente, "falta un campo"));
        assertEquals(List.of(transitoria, permanente), ids(pendientes.bloquearPendientes(ESQUEMA, 50, 2)));
        assertEquals(2, pendientes.marcarErrorPermanente(ESQUEMA, permanente, "falta un campo"));

        assertEquals(List.of(transitoria), ids(pendientes.bloquearPendientes(ESQUEMA, 50, 2)));
        assertEquals(1, pendientes.resumir(ESQUEMA, 2).cantidad());
        assertEquals("Error permanente: falta un campo", texto("ultimo_error", permanente));

        jdbc.sql("UPDATE notificaciones.outbox SET intentos = 0 WHERE id = ?").param(permanente).update();
        assertEquals(List.of(transitoria, permanente), ids(pendientes.bloquearPendientes(ESQUEMA, 50, 2)));
    }

    /** siLaTransaccionFallaLasMarcasSeDeshacen verifica que la fila vuelve a quedar pendiente */
    @Test
    void siLaTransaccionFallaLasMarcasSeDeshacen() {
        UUID fila = insertar(10);

        assertThrows(IllegalStateException.class, () -> pendientes.enTransaccion(() -> {
            pendientes.marcarPublicado(ESQUEMA, fila);
            throw new IllegalStateException("corte a medio lote");
        }));

        assertNull(texto("publicado_en", fila));
    }

    /** rechazaUnEsquemaQueNoEsUnModulo verifica que el nombre no llega al SQL */
    @Test
    void rechazaUnEsquemaQueNoEsUnModulo() {
        assertThrows(IllegalArgumentException.class, () -> pendientes.resumir("public; DROP TABLE x", 20));
    }

    /** publicaLoQueEscribeLaOutboxDeNotificaciones recorre un ciclo completo con el adaptador real y un productor falso */
    @Test
    void publicaLoQueEscribeLaOutboxDeNotificaciones() {
        BoletoEmitido boleto = new BoletoEmitido(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "evento-1", "asiento-1", "comprador-1", Instant.parse("2027-01-02T03:04:05.678Z"));
        new OutboxJdbc(jdbc, () -> "corr-real").registrar(boleto);
        ProductorFalso productor = new ProductorFalso();

        new PublicadorDeOutbox(pendientes, new ConversorDeEventos(new EsquemasDeEventos()), productor,
                propiedades(20)).publicarPendientes();

        ProductorFalso.Envio envio = productor.envios.getFirst();
        assertEquals(boleto.reservaId().toString(), envio.evento().clave());
        assertEquals("boleto-emitido", envio.evento().topico());
        assertEquals("corr-real", envio.correlacion());
        assertEquals(envio.evento().id().toString(), envio.registro().get("eventId"));
        assertEquals(boleto.ocurridoEn().toEpochMilli(), envio.registro().get("occurredAt"));
        assertEquals(boleto.boletoId().toString(), envio.registro().get("boletoId"));
        assertNotNull(texto("publicado_en", envio.evento().id()));
    }

    /** laTrazaGuardadaLlegaAlPublicadorYSeBorraAlPublicar recorre outbox_trazas sin tocar las columnas de la outbox */
    @Test
    void laTrazaGuardadaLlegaAlPublicadorYSeBorraAlPublicar() {
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        BoletoEmitido boleto = new BoletoEmitido(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "evento-1", "asiento-1", "comprador-1", Instant.parse("2027-01-02T03:04:05.678Z"));
        new OutboxJdbc(jdbc, () -> "corr-traza", () -> traceparent).registrar(boleto);
        new OutboxJdbc(jdbc, () -> "corr-sin-traza", () -> null).registrar(boleto);
        assertEquals(1, cantidad("notificaciones.outbox_trazas"));

        List<EventoPendiente> bloqueadas = new ArrayList<>();
        pendientes.esquemasConOutbox();
        pendientes.enTransaccion(() -> bloqueadas.addAll(pendientes.bloquearPendientes(ESQUEMA, 10, 20)));

        assertEquals(List.of(traceparent), bloqueadas.stream()
                .filter(fila -> fila.correlacion().equals("corr-traza")).map(EventoPendiente::traza).toList());
        assertEquals(Collections.singletonList(null), bloqueadas.stream()
                .filter(fila -> fila.correlacion().equals("corr-sin-traza")).map(EventoPendiente::traza).toList());

        new PublicadorDeOutbox(pendientes, new ConversorDeEventos(new EsquemasDeEventos()), new ProductorFalso(),
                propiedades(20)).publicarPendientes();

        assertEquals(0, cantidad("notificaciones.outbox_trazas"));
        assertEquals(List.of("id", "tipo_evento", "topico", "clave", "payload", "correlation_id", "creado_en",
                "publicado_en", "intentos", "ultimo_error"), columnas("outbox"));
    }

    /** cantidad cuenta las filas de una tabla */
    private static int cantidad(String tabla) {
        return jdbc.sql("SELECT count(*) FROM " + tabla).query(Integer.class).single();
    }

    /** columnas devuelve las columnas de una tabla de Notificaciones en su orden */
    private static List<String> columnas(String tabla) {
        return jdbc.sql("SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = ?"
                        + " ORDER BY ordinal_position")
                .params(ESQUEMA, tabla)
                .query(String.class)
                .list();
    }

    /** propiedades arma una configuración del publicador con el máximo de intentos indicado */
    private static PropiedadesDeEventos propiedades(int maximoIntentos) {
        return new PropiedadesDeEventos("127.0.0.1:1", "http://127.0.0.1:1", Duration.ofSeconds(60), 50,
                maximoIntentos, Duration.ofSeconds(30), Duration.ofSeconds(1));
    }

    /** insertar crea una fila pendiente con la antigüedad indicada en segundos */
    private static UUID insertar(int segundos) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO notificaciones.outbox (id, tipo_evento, topico, clave, payload, creado_en)"
                        + " VALUES (?, 'BoletoEmitido', 'boleto-emitido', 'r', '{}', now() - make_interval(secs => ?))")
                .params(id, segundos)
                .update();
        return id;
    }

    /** texto devuelve una columna de una fila como texto, posiblemente nulo */
    private static String texto(String columna, UUID id) {
        return jdbc.sql("SELECT " + columna + "::text FROM notificaciones.outbox WHERE id = ?")
                .param(id)
                .query((fila, numero) -> java.util.Optional.ofNullable(fila.getString(1)))
                .single()
                .orElse(null);
    }

    /** ids extrae los identificadores en el orden recibido */
    private static List<UUID> ids(List<EventoPendiente> eventos) {
        return eventos.stream().map(EventoPendiente::id).toList();
    }

    /** RelojManual es un reloj que solo avanza cuando la prueba lo pide */
    private static final class RelojManual extends Clock {

        private Instant ahora = Instant.parse("2027-01-01T00:00:00Z");

        /** avanzar mueve el reloj hacia adelante */
        void avanzar(Duration tiempo) {
            ahora = ahora.plus(tiempo);
        }

        /** instant devuelve la hora actual del reloj */
        @Override
        public Instant instant() {
            return ahora;
        }

        /** getZone devuelve la zona fija en UTC */
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        /** withZone devuelve el mismo reloj porque la zona no afecta a las pruebas */
        @Override
        public Clock withZone(ZoneId zona) {
            return this;
        }
    }
}
