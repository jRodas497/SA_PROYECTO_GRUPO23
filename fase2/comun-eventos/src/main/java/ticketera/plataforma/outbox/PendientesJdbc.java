package ticketera.plataforma.outbox;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** PendientesJdbc lee y marca las tablas outbox de cada esquema en PostgreSQL */
public final class PendientesJdbc implements RepositorioDePendientes {

    /** LARGO_DEL_ERROR es el máximo de caracteres que se guardan en ultimo_error */
    static final int LARGO_DEL_ERROR = 500;

    /** PREFIJO_PERMANENTE distingue en ultimo_error las fallas que sí tienen un máximo de intentos */
    static final String PREFIJO_PERMANENTE = "Error permanente: ";

    /** PENDIENTE filtra las filas sin publicar, menos las que agotaron sus intentos por un error permanente */
    private static final String PENDIENTE = " WHERE publicado_en IS NULL AND (intentos < ?"
            + " OR ultimo_error IS NULL OR ultimo_error NOT LIKE '" + PREFIJO_PERMANENTE + "%')";

    private final JdbcClient jdbc;
    private final TransactionTemplate transaccion;
    private final List<String> modulos;
    private final Duration refresco;
    private final Clock reloj;
    private List<String> conOutbox = List.of();
    private Set<String> conTrazas = Set.of();
    private Instant consultadoEn;

    /** PendientesJdbc recibe la base, los módulos que pueden tener outbox y cada cuánto se vuelve a mirar cuáles la tienen */
    public PendientesJdbc(JdbcClient jdbc, PlatformTransactionManager gestor, List<String> modulos,
            Duration refresco, Clock reloj) {
        this.jdbc = jdbc;
        this.transaccion = new TransactionTemplate(gestor);
        this.modulos = List.copyOf(modulos);
        this.refresco = refresco;
        this.reloj = reloj;
    }

    /**
     * esquemasConOutbox consulta information_schema cuando vence el refresco y respeta el orden de los módulos; de paso
     * anota qué esquemas ya tienen la tabla outbox_trazas
     */
    @Override
    public synchronized List<String> esquemasConOutbox() {
        Instant ahora = reloj.instant();
        if (consultadoEn == null || !ahora.isBefore(consultadoEn.plus(refresco))) {
            Set<String> existentes = jdbc.sql("SELECT table_schema FROM information_schema.tables"
                            + " WHERE table_name = 'outbox' AND table_schema IN (:modulos)")
                    .param("modulos", modulos)
                    .query(String.class)
                    .set();
            conOutbox = modulos.stream().filter(existentes::contains).toList();
            conTrazas = jdbc.sql("SELECT table_schema FROM information_schema.tables"
                            + " WHERE table_name = 'outbox_trazas' AND table_schema IN (:modulos)")
                    .param("modulos", modulos)
                    .query(String.class)
                    .set();
            consultadoEn = ahora;
        }
        return conOutbox;
    }

    /** resumir cuenta las filas pendientes y mide la antigüedad con el reloj de la base */
    @Override
    public ResumenDePendientes resumir(String esquema, int maximoIntentos) {
        return jdbc.sql("SELECT count(*) AS cantidad,"
                        + " COALESCE(floor(EXTRACT(EPOCH FROM now() - min(creado_en))), 0) AS segundos"
                        + " FROM " + tabla(esquema) + PENDIENTE)
                .param(maximoIntentos)
                .query((fila, numero) -> new ResumenDePendientes(
                        fila.getInt("cantidad"), Duration.ofSeconds(fila.getLong("segundos"))))
                .single();
    }

    /** enTransaccion confirma al terminar el trabajo y deshace las marcas si algo falla */
    @Override
    public void enTransaccion(Runnable trabajo) {
        transaccion.executeWithoutResult(estado -> trabajo.run());
    }

    /**
     * bloquearPendientes usa FOR UPDATE SKIP LOCKED para que dos publicadores no tomen la misma fila y trae el
     * traceparent guardado aparte, si el esquema tiene outbox_trazas
     */
    @Override
    public List<EventoPendiente> bloquearPendientes(String esquema, int lote, int maximoIntentos) {
        return jdbc.sql("SELECT id, tipo_evento, topico, clave, payload::text AS contenido, correlation_id, "
                        + traza(esquema) + " AS traza"
                        + " FROM " + tabla(esquema) + " o"
                        + PENDIENTE
                        + " ORDER BY creado_en, id LIMIT ? FOR UPDATE SKIP LOCKED")
                .params(maximoIntentos, lote)
                .query((fila, numero) -> new EventoPendiente(
                        fila.getObject("id", UUID.class),
                        fila.getString("tipo_evento"),
                        fila.getString("topico"),
                        fila.getString("clave"),
                        fila.getString("contenido"),
                        fila.getString("correlation_id"),
                        fila.getString("traza")))
                .list();
    }

    /** marcarPublicado llena publicado_en con la hora real, limpia el último error y borra el traceparent ya usado */
    @Override
    public void marcarPublicado(String esquema, UUID id) {
        jdbc.sql("UPDATE " + tabla(esquema)
                        + " SET publicado_en = clock_timestamp(), ultimo_error = NULL WHERE id = ?")
                .param(id)
                .update();
        if (tieneTrazas(esquema)) {
            jdbc.sql("DELETE FROM " + esquema + ".outbox_trazas WHERE evento_id = ?")
                    .param(id)
                    .update();
        }
    }

    /** marcarErrorTransitorio guarda el error sin que la fila deje de estar pendiente */
    @Override
    public void marcarErrorTransitorio(String esquema, UUID id, String error) {
        anotar(esquema, id, error);
    }

    /** marcarErrorPermanente antepone el prefijo que permite abandonar la fila al llegar al máximo */
    @Override
    public int marcarErrorPermanente(String esquema, UUID id, String error) {
        return anotar(esquema, id, PREFIJO_PERMANENTE + error);
    }

    /** anotar recorta el error, lo guarda y devuelve los intentos acumulados */
    private int anotar(String esquema, UUID id, String error) {
        String recortado = error.length() <= LARGO_DEL_ERROR ? error : error.substring(0, LARGO_DEL_ERROR);
        return jdbc.sql("UPDATE " + tabla(esquema)
                        + " SET intentos = intentos + 1, ultimo_error = ? WHERE id = ? RETURNING intentos")
                .params(recortado, id)
                .query(Integer.class)
                .single();
    }

    /** traza arma la subconsulta del traceparent de la fila, o NULL si el esquema todavía no tiene outbox_trazas */
    private String traza(String esquema) {
        return tieneTrazas(esquema)
                ? "(SELECT t.traceparent FROM " + esquema + ".outbox_trazas t WHERE t.evento_id = o.id)"
                : "CAST(NULL AS text)";
    }

    /** tieneTrazas indica si en la última consulta a information_schema el esquema tenía outbox_trazas */
    private synchronized boolean tieneTrazas(String esquema) {
        return conTrazas.contains(esquema);
    }

    /** tabla arma el nombre calificado y rechaza un esquema que no sea de la lista de módulos */
    private String tabla(String esquema) {
        if (!modulos.contains(esquema)) {
            throw new IllegalArgumentException("Esquema fuera de la lista de módulos: " + esquema);
        }
        return esquema + ".outbox";
    }
}
