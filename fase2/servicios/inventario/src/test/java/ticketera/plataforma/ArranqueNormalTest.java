package ticketera.plataforma;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.programacion.TareaDeExpiracion;
import ticketera.plataforma.configuracion.BaseDePrueba;
import ticketera.plataforma.configuracion.ModoDeMigracion;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.outbox.PublicadorDeOutbox;

/** ArranqueNormalTest arranca el servicio sobre PostgreSQL real y comprueba que no migra y que expira y publica solo */
@Testcontainers(disabledWithoutDocker = true)
class ArranqueNormalTest {

    /** POSTGRES es la base real; cada prueba crea en ella una base lógica propia */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** elArranqueNormalNoMigra verifica que sobre un esquema vacío el servicio abre sus puertos y no crea tablas */
    @Test
    void elArranqueNormalNoMigra() throws Exception {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "sin_migrar", true);

        try (ConfigurableApplicationContext contexto = arrancar(base)) {
            Thread.sleep(Duration.ofSeconds(1));

            assertThat(contexto.getBean(GrpcServerLifecycle.class).getPort()).isPositive();
            assertThat(contexto.getBean(ServidorInterno.class).puerto()).isPositive();
            assertThat(base.tablas()).isEmpty();
        }
    }

    /** conLaBaseMigradaExpiraYPublica verifica la tarea programada y que el publicador intenta enviar su evento */
    @Test
    void conLaBaseMigradaExpiraYPublica() throws Exception {
        BaseDePrueba base = BaseDePrueba.nueva(POSTGRES, "migrada", true);
        assertThat(ModoDeMigracion.ejecutar(base.argumentos())).isZero();
        base.ejecutar("INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero,"
                + " estado) VALUES ('evento-1', 'A-1', 'zona-1', 'General', 'A', 1, 'DISPONIBLE')");
        base.ejecutar("INSERT INTO inventario.reservas (reserva_id, comprador_id, request_id, evento_id, asiento_id,"
                + " zona_id, estado, creada_en, expires_at, actualizada_en) VALUES"
                + " ('20000000-0000-4000-8000-000000000001', 'comprador-1', 'solicitud-1', 'evento-1', 'A-1',"
                + " 'zona-1', 'ACTIVA', now() - interval '11 minutes', now() - interval '1 minute', now())");
        base.ejecutar("UPDATE inventario.asientos_evento SET estado = 'RESERVADO',"
                + " reserva_id = '20000000-0000-4000-8000-000000000001'");

        try (ConfigurableApplicationContext contexto = arrancar(base)) {
            assertThat(contexto.getBeanNamesForType(TareaDeExpiracion.class)).hasSize(1);
            assertThat(contexto.getBeanNamesForType(PublicadorDeOutbox.class)).hasSize(1);

            assertThat(esperar(base, "SELECT estado FROM inventario.reservas", "EXPIRADA")).containsExactly("EXPIRADA");
            assertThat(base.consultar("SELECT estado FROM inventario.asientos_evento")).containsExactly("DISPONIBLE");
            assertThat(esperar(base, "SELECT tipo_evento FROM inventario.outbox WHERE ultimo_error IS NOT NULL",
                    "ReservaExpirada")).containsExactly("ReservaExpirada");
        }
    }

    /** arrancar levanta la aplicación con intervalos cortos y con Kafka y el registro de esquemas cerrados */
    private static ConfigurableApplicationContext arrancar(BaseDePrueba base) {
        return new SpringApplicationBuilder(Aplicacion.class).run(base.argumentos(
                "--spring.grpc.server.port=0",
                "--ticketera.inventario.interno.puerto=0",
                "--ticketera.inventario.expiracion.intervalo=PT0.2S",
                "--ticketera.eventos.intervalo=200ms",
                "--ticketera.eventos.tiempo-envio=1s",
                "--ticketera.eventos.servidores=127.0.0.1:1",
                "--ticketera.eventos.registro-url=http://127.0.0.1:1"));
    }

    /** esperar repite la consulta hasta que devuelve el valor esperado o pasan veinte segundos */
    private static List<String> esperar(BaseDePrueba base, String sql, String valor)
            throws SQLException, InterruptedException {
        long limite = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        List<String> filas = base.consultar(sql);
        while (!filas.contains(valor) && System.nanoTime() < limite) {
            Thread.sleep(200);
            filas = base.consultar(sql);
        }
        return filas;
    }
}
