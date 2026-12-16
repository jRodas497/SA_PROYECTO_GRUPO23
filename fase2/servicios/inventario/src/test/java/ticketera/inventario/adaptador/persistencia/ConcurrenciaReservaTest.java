package ticketera.inventario.adaptador.persistencia;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento.Solicitud;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.Reserva;

/** Cero sobreventa contra PostgreSQL real: muchas solicitudes simultáneas por el mismo asiento. */
@Testcontainers(disabledWithoutDocker = true)
class ConcurrenciaReservaTest {

    private static final int SOLICITUDES = 200;

    private final JdbcClient jdbc = PostgresDePrueba.jdbc();
    private final AsientosJdbc asientos = new AsientosJdbc(jdbc);
    private final TransaccionesJdbc transacciones = PostgresDePrueba.transacciones();
    private final ReservarAsiento reservar = new ReservarAsiento(asientos, new ReservasJdbc(jdbc),
            new OutboxJdbc(jdbc), transacciones, Clock.fixed(Instant.parse("2026-12-12T20:00:00Z"), ZoneOffset.UTC));
    private final String eventoId = "evento-" + UUID.randomUUID();

    private List<Object> lanzarAlMismoTiempo(List<Solicitud> solicitudes) throws Exception {
        new InicializarAsientos(asientos, transacciones)
                .ejecutar(eventoId, List.of(new DatosAsiento("A-1-1", "zona-a", "A", "1", 1)));
        CountDownLatch salida = new CountDownLatch(1);
        List<Future<Object>> futuros = new ArrayList<>();
        try (ExecutorService hilos = Executors.newFixedThreadPool(solicitudes.size())) {
            for (Solicitud s : solicitudes) {
                futuros.add(hilos.submit(() -> {
                    salida.await(); // todos esperan la misma señal para salir juntos
                    try {
                        return reservar.ejecutar(s);
                    } catch (RuntimeException e) {
                        return e;
                    }
                }));
            }
            salida.countDown();
            List<Object> resultados = new ArrayList<>();
            for (Future<Object> f : futuros) {
                resultados.add(f.get());
            }
            return resultados;
        }
    }

    @Test
    void doscientasSolicitudesPorElMismoAsientoDejanUnaSolaReserva() throws Exception {
        List<Solicitud> solicitudes = new ArrayList<>();
        for (int i = 0; i < SOLICITUDES; i++) {
            solicitudes.add(new Solicitud("comprador-" + i + "-" + eventoId, eventoId, "A-1-1", "req-" + i));
        }

        long inicio = System.nanoTime();
        List<Object> resultados = lanzarAlMismoTiempo(solicitudes);
        long milisegundos = (System.nanoTime() - inicio) / 1_000_000;

        Map<String, Integer> conteo = new ConcurrentHashMap<>();
        for (Object r : resultados) {
            String clave = r instanceof Reserva ? "OK"
                    : r instanceof ErrorInventario e ? e.motivo().name()
                    : "ERROR " + r.getClass().getSimpleName() + ": " + r;
            conteo.merge(clave, 1, Integer::sum);
        }
        System.out.printf("%d solicitudes simultaneas por %s/A-1-1 en %d ms: %s%n",
                SOLICITUDES, eventoId, milisegundos, conteo);

        assertThat(conteo).containsExactlyInAnyOrderEntriesOf(
                Map.of("OK", 1, "ASIENTO_NO_DISPONIBLE", SOLICITUDES - 1));
        Reserva ganadora = (Reserva) resultados.stream().filter(Reserva.class::isInstance).findFirst().orElseThrow();
        assertThat(jdbc.sql("SELECT estado, reserva_id FROM inventario.asientos_evento WHERE evento_id = ? AND asiento_id = 'A-1-1'")
                .param(eventoId).query((rs, n) -> rs.getString(1) + " " + rs.getObject(2)).single())
                .isEqualTo("RESERVADO " + ganadora.reservaId());
        assertThat(jdbc.sql("SELECT count(*) FROM inventario.reservas WHERE evento_id = ?")
                .param(eventoId).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM inventario.outbox WHERE tipo_evento = 'ReservaCreada' AND payload->>'eventoId' = ?")
                .param(eventoId).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void reintentosSimultaneosDelMismoRequestDevuelvenLaMismaReserva() throws Exception {
        List<Solicitud> mismas = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            mismas.add(new Solicitud("comprador-1-" + eventoId, eventoId, "A-1-1", "req-1"));
        }

        List<Object> resultados = lanzarAlMismoTiempo(mismas);

        assertThat(resultados).allMatch(Reserva.class::isInstance);
        assertThat(resultados.stream().map(r -> ((Reserva) r).reservaId()).distinct()).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM inventario.outbox WHERE payload->>'eventoId' = ?")
                .param(eventoId).query(Long.class).single()).isEqualTo(1L);
    }
}
