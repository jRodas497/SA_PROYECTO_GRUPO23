package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.aplicacion.ExpirarReservas;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.plataforma.configuracion.BaseDePrueba;
import ticketera.plataforma.configuracion.ModoDeMigracion;

/** AsientosPorEventoTest lee por /actuator/prometheus los asientos disponibles y reservados con el servicio completo */
@Testcontainers(disabledWithoutDocker = true)
class AsientosPorEventoTest {

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static BaseDePrueba base;
    private static ConfigurableApplicationContext contexto;

    /** arrancar migra una base y levanta el servicio con una vigencia de un segundo */
    @BeforeAll
    static void arrancar() throws Exception {
        base = BaseDePrueba.nueva(POSTGRES, "asientos_por_evento", true);
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();
        contexto = servicio("PT1S");
    }

    /** detener cierra la aplicación */
    @AfterAll
    static void detener() {
        contexto.close();
    }

    /** elCicloDeUnaReservaSeVeEnLasDosSeries verifica reservar, confirmar, liberar y expirar con valores exactos */
    @Test
    void elCicloDeUnaReservaSeVeEnLasDosSeries() throws Exception {
        String evento = sembrar(3);
        esperar(evento, 3, 0);

        UUID primera = reservar(evento, 1);
        esperar(evento, 2, 1);
        UUID segunda = reservar(evento, 2);
        esperar(evento, 1, 2);

        contexto.getBean(GestionReservas.class).confirmar(primera, UUID.randomUUID());
        esperar(evento, 1, 1);

        contexto.getBean(GestionReservas.class).liberar(segunda);
        esperar(evento, 2, 0);

        UUID tercera = reservar(evento, 3);
        esperar(evento, 1, 1);
        base.ejecutar("UPDATE inventario.reservas SET creada_en = now() - interval '11 minutes',"
                + " expires_at = now() - interval '1 minute' WHERE reserva_id = '" + tercera + "'");
        esperar(evento, 1, 0);

        assertThat(contexto.getBean(ExpirarReservas.class).ejecutar()).isPositive();
        esperar(evento, 2, 0);
    }

    /** unEventoAgotadoSigueApareciendoConCero verifica que la serie ya vista no desaparece al venderse todo */
    @Test
    void unEventoAgotadoSigueApareciendoConCero() throws Exception {
        String evento = sembrar(1);
        String otro = sembrar(2);
        esperar(evento, 1, 0);
        esperar(otro, 2, 0);

        contexto.getBean(GestionReservas.class).confirmar(reservar(evento, 1), UUID.randomUUID());

        esperar(evento, 0, 0);
        esperar(otro, 2, 0);
    }

    /** unEventoSinAsientosPorVenderNuncaSeRegistra verifica el criterio de alta */
    @Test
    void unEventoSinAsientosPorVenderNuncaSeRegistra() throws Exception {
        String evento = vendido();
        String visible = sembrar(1);
        esperar(visible, 1, 0);

        assertThat(cuerpo()).doesNotContain(evento);
    }

    /** unaVigenciaInvalidaHaceFallarElArranque verifica el mensaje con valores bajo, sobre el rango y ajenos al tipo */
    @Test
    void unaVigenciaInvalidaHaceFallarElArranque() {
        for (String invalida : new String[] {"PT0S", "PT0.5S", "PT6M", "-PT5S"}) {
            assertThatThrownBy(() -> servicio(invalida).close())
                    .hasStackTraceContaining("La vigencia de las métricas de asientos debe estar entre");
        }
        assertThatThrownBy(() -> servicio("cinco").close()).isInstanceOf(RuntimeException.class);
    }

    /** servicio arranca la aplicación con puertos libres, sin expiración ni publicación durante la prueba */
    private static ConfigurableApplicationContext servicio(String vigencia) {
        return new SpringApplicationBuilder(Aplicacion.class).run(base.argumentos(
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--ticketera.inventario.expiracion.intervalo=PT10M",
                "--ticketera.inventario.metricas.asientos.vigencia=" + vigencia,
                "--ticketera.eventos.intervalo=10m",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1"));
    }

    /** sembrar crea un evento nuevo con la cantidad de asientos pedida y devuelve su id */
    private static String sembrar(int cantidad) throws SQLException {
        String evento = UUID.randomUUID().toString();
        base.ejecutar("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)"
                + " SELECT '" + evento + "', 'A-' || n, 'zona-1', 'General', 'A', n"
                + " FROM generate_series(1, " + cantidad + ") AS n");
        return evento;
    }

    /** vendido crea de una vez un evento con un asiento VENDIDO y su reserva CONFIRMADA, y devuelve su id */
    private static String vendido() throws SQLException {
        String evento = UUID.randomUUID().toString();
        UUID reserva = UUID.randomUUID();
        base.ejecutar("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero,"
                + " estado, reserva_id) VALUES ('" + evento + "', 'A-1', 'zona-1', 'General', 'A', 1, 'VENDIDO', '"
                + reserva + "');"
                + " INSERT INTO inventario.reservas (reserva_id, comprador_id, request_id, evento_id, asiento_id,"
                + " zona_id, estado, creada_en, expires_at, orden_id, actualizada_en) VALUES ('" + reserva
                + "', 'comprador-1', '" + reserva + "', '" + evento + "', 'A-1', 'zona-1', 'CONFIRMADA',"
                + " now() - interval '1 minute', now() + interval '9 minutes', '" + UUID.randomUUID()
                + "', now())");
        return evento;
    }

    /** reservar reserva un asiento del evento y devuelve el id de la reserva */
    private static UUID reservar(String evento, int numero) {
        return contexto.getBean(ReservarAsiento.class)
                .ejecutar(new ReservarAsiento.Solicitud(
                        "comprador-1", evento, "A-" + numero, UUID.randomUUID().toString()))
                .reservaId();
    }

    /** esperar repite la lectura hasta que las dos series valen lo esperado o se acaban diez segundos */
    private static void esperar(String evento, long disponibles, long reservados) throws Exception {
        String ultimo = "";
        long limite = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < limite) {
            ultimo = "disponibles=" + valor("ticketera_asientos_disponibles", evento)
                    + " reservados=" + valor("ticketera_asientos_reservados", evento);
            if (ultimo.equals("disponibles=" + disponibles + ".0 reservados=" + reservados + ".0")) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("esperado disponibles=" + disponibles + " reservados=" + reservados
                + " y se leyó " + ultimo);
    }

    /** valor devuelve el valor publicado de la serie del evento, o "ausente" si no se publica */
    private static String valor(String serie, String evento) throws Exception {
        Matcher coincidencia = Pattern.compile("^" + serie + "\\{[^}]*evento_id=\"" + evento + "\"[^}]*\\} (\\S+)$",
                Pattern.MULTILINE).matcher(cuerpo());
        return coincidencia.find() ? coincidencia.group(1) : "ausente";
    }

    /** cuerpo lee /actuator/prometheus del servicio compartido */
    private static String cuerpo() throws Exception {
        int puerto = contexto.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        HttpResponse<String> respuesta = HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(respuesta.statusCode()).isEqualTo(200);
        return respuesta.body();
    }
}
