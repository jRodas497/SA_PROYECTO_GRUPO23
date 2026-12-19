package ticketera.plataforma.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.persistencia.OutboxJdbc;
import ticketera.inventario.dominio.Reserva;
import ticketera.inventario.dominio.ReservaCreada;
import ticketera.inventario.dominio.ReservaExpirada;
import ticketera.plataforma.configuracion.MigracionesPorModulo;
import ticketera.plataforma.configuracion.ModulosDePersistencia;
import ticketera.plataforma.eventos.ConversorDeEventos;
import ticketera.plataforma.eventos.EsquemasDeEventos;

/** DosPublicadoresTest comprueba que dos réplicas publicando a la vez sobre inventario.outbox no repiten ningún mensaje */
@Testcontainers(disabledWithoutDocker = true)
class DosPublicadoresTest {

    /** POSTGRES es la base real de la prueba */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** RESERVAS es la cantidad de reservas, cada una con un evento en cada tópico */
    private static final int RESERVAS = 20;

    /** cadaReservaQuedaConUnSoloMensajePorTopico obliga a las dos a tener filas tomadas al mismo tiempo */
    @Test
    void cadaReservaQuedaConUnSoloMensajePorTopico() throws InterruptedException {
        try (HikariDataSource fuente = new HikariDataSource()) {
            fuente.setJdbcUrl(POSTGRES.getJdbcUrl());
            fuente.setUsername(POSTGRES.getUsername());
            fuente.setPassword(POSTGRES.getPassword());
            JdbcClient jdbc = JdbcClient.create(fuente);
            jdbc.sql("CREATE SCHEMA inventario").update();
            new MigracionesPorModulo(ModulosDePersistencia.NOMBRES).migrar(fuente);
            registrarEventos(new OutboxJdbc(jdbc, () -> null));
            CyclicBarrier ambasEnviando = new CyclicBarrier(2);
            ProductorAnotador primero = new ProductorAnotador(ambasEnviando);
            ProductorAnotador segundo = new ProductorAnotador(ambasEnviando);
            PublicadorDeOutbox unaReplica = publicador(fuente, primero);
            PublicadorDeOutbox otraReplica = publicador(fuente, segundo);

            unaReplica.iniciar();
            otraReplica.iniciar();
            try {
                esperarSinPendientes(jdbc);
            } finally {
                unaReplica.detener();
                otraReplica.detener();
            }

            List<EventoPendiente> enviados = new ArrayList<>(primero.enviados);
            enviados.addAll(segundo.enviados);
            assertThat(primero.enviados).isNotEmpty();
            assertThat(segundo.enviados).isNotEmpty();
            assertThat(enviados).extracting(EventoPendiente::id).doesNotHaveDuplicates().hasSize(RESERVAS * 2);
            assertThat(enviados.stream()
                    .map(evento -> evento.topico() + "/" + evento.clave())
                    .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
                    .values())
                    .hasSize(RESERVAS * 2)
                    .containsOnly(1L);
        }
    }

    /** registrarEventos guarda un ReservaCreada y un ReservaExpirada por reserva, como lo hacen los casos de uso */
    private static void registrarEventos(OutboxJdbc outbox) {
        Instant ahora = Instant.parse("2027-01-15T18:00:00Z");
        for (int i = 0; i < RESERVAS; i++) {
            Reserva reserva = Reserva.nueva(UUID.randomUUID(), "comprador-" + i, "solicitud-" + i, "evento-1",
                    "asiento-" + i, "zona-1", ahora);
            outbox.registrar(ReservaCreada.de(reserva));
            outbox.registrar(ReservaExpirada.de(reserva, ahora.plus(Reserva.DURACION)));
        }
    }

    /** publicador arma una réplica con lotes pequeños, para que ninguna se quede con todas las filas */
    private static PublicadorDeOutbox publicador(HikariDataSource fuente, ProductorDeEventos productor) {
        PropiedadesDeEventos propiedades = new PropiedadesDeEventos("sin-kafka:9092", "http://sin-registro",
                Duration.ofMillis(50), 5, 20, Duration.ofSeconds(30), Duration.ofSeconds(1));
        PendientesJdbc pendientes = new PendientesJdbc(JdbcClient.create(fuente),
                new DataSourceTransactionManager(fuente), ModulosDePersistencia.NOMBRES,
                propiedades.refrescoTablas(), Clock.systemUTC());
        return new PublicadorDeOutbox(pendientes, new ConversorDeEventos(new EsquemasDeEventos()),
                productor, propiedades);
    }

    /** esperarSinPendientes espera hasta que todas las filas queden marcadas como publicadas */
    private static void esperarSinPendientes(JdbcClient jdbc) throws InterruptedException {
        long limite = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        String pendientes = "SELECT count(*) FROM inventario.outbox WHERE publicado_en IS NULL";
        while (jdbc.sql(pendientes).query(Integer.class).single() > 0 && System.nanoTime() < limite) {
            Thread.sleep(50);
        }
        assertThat(jdbc.sql(pendientes).query(Integer.class).single()).isZero();
    }

    /** ProductorAnotador guarda lo enviado y, en su primer envío, espera a que la otra réplica también esté enviando */
    private static final class ProductorAnotador implements ProductorDeEventos {

        private final List<EventoPendiente> enviados = new CopyOnWriteArrayList<>();
        private final CyclicBarrier ambasEnviando;
        private boolean esperado;

        /** ProductorAnotador recibe la barrera compartida */
        ProductorAnotador(CyclicBarrier ambasEnviando) {
            this.ambasEnviando = ambasEnviando;
        }

        /** enviar anota el evento y confirma la entrega */
        @Override
        public Confirmacion enviar(EventoPendiente evento, GenericRecord registro, String correlacion) {
            if (!esperado) {
                esperado = true;
                try {
                    ambasEnviando.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException | BrokenBarrierException | TimeoutException falla) {
                    throw new IllegalStateException("La otra réplica no llegó a enviar", falla);
                }
            }
            enviados.add(evento);
            return new Confirmacion(0, enviados.size() - 1L);
        }

        /** close no tiene nada que cerrar */
        @Override
        public void close() {
        }
    }
}
