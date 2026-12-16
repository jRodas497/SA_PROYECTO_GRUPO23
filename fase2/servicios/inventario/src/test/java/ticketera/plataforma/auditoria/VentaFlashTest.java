package ticketera.plataforma.auditoria;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.adaptador.persistencia.AsientosJdbc;
import ticketera.inventario.adaptador.persistencia.OutboxJdbc;
import ticketera.inventario.adaptador.persistencia.ReservasJdbc;
import ticketera.inventario.adaptador.persistencia.TransaccionesJdbc;
import ticketera.inventario.aplicacion.DistribucionDeEventos;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.aplicacion.InicializarAsientos;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.Reserva;

/** VentaFlashTest lanza a la vez más solicitudes que asientos tiene la final y exige que no haya sobreventa */
@Testcontainers(disabledWithoutDocker = true)
class VentaFlashTest {

    /** POSTGRES es la base real, solo para esta prueba porque deja mil reservas activas */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** INTENTOS_POR_ASIENTO es cuántos compradores distintos piden cada asiento */
    private static final int INTENTOS_POR_ASIENTO = 2;

    /** CONEXIONES es el tamaño del pool, o sea cuántas solicitudes compiten a la vez dentro de la base */
    private static final int CONEXIONES = 40;

    /** VENDIDAS es cuántas reservas se confirman después para que la auditoría también revise asientos vendidos */
    private static final int VENDIDAS = 200;

    /** dosMilSolicitudesPorMilAsientosDejanMilReservasSinSobreventa mide la ráfaga y después audita la base */
    @Test
    void dosMilSolicitudesPorMilAsientosDejanMilReservasSinSobreventa() throws Exception {
        try (HikariDataSource fuente = Auditoria.migrada(POSTGRES, CONEXIONES)) {
            JdbcClient jdbc = JdbcClient.create(fuente);
            AsientosJdbc asientos = new AsientosJdbc(jdbc);
            ReservasJdbc reservas = new ReservasJdbc(jdbc);
            TransaccionesJdbc transacciones = new TransaccionesJdbc(new DataSourceTransactionManager(fuente));
            DistribucionDeEventos.Evento laFinal = DistribucionDeEventos.EVENTOS.getLast();
            List<DatosAsiento> datos = laFinal.asientos();
            assertThat(new InicializarAsientos(asientos, transacciones).ejecutar(laFinal.eventoId(), datos))
                    .isEqualTo(1000);
            ReservarAsiento reservar = new ReservarAsiento(
                    asientos, reservas, new OutboxJdbc(jdbc), transacciones, Clock.systemUTC());

            List<Object> resultados = lanzarAlMismoTiempo(reservar, solicitudes(laFinal.eventoId(), datos));

            Map<String, Integer> conteo = new TreeMap<>();
            resultados.forEach(r -> conteo.merge(clase(r), 1, Integer::sum));
            assertThat(conteo).containsExactlyInAnyOrderEntriesOf(Map.of("OK", 1000, "ASIENTO_NO_DISPONIBLE", 1000));

            List<Reserva> ganadoras = resultados.stream()
                    .filter(Reserva.class::isInstance)
                    .map(Reserva.class::cast)
                    .toList();
            assertThat(ganadoras).extracting(Reserva::asientoId)
                    .containsExactlyInAnyOrderElementsOf(datos.stream().map(DatosAsiento::asientoId).toList());
            assertThat(contar(jdbc, "SELECT count(*) FROM inventario.reservas")).isEqualTo(1000);
            assertThat(contar(jdbc, "SELECT count(DISTINCT (evento_id, asiento_id)) FROM inventario.reservas"))
                    .isEqualTo(1000);
            assertThat(contar(jdbc, "SELECT count(*) FROM inventario.asientos_evento WHERE estado = 'RESERVADO'"))
                    .isEqualTo(1000);
            assertThat(contar(jdbc, "SELECT count(*) FROM inventario.outbox WHERE tipo_evento = 'ReservaCreada'"))
                    .isEqualTo(1000);
            try (Connection conexion = fuente.getConnection()) {
                assertThat(Auditoria.filas(conexion)).isEmpty();
            }

            GestionReservas gestion = new GestionReservas(asientos, reservas, transacciones, Clock.systemUTC());
            ganadoras.stream().limit(VENDIDAS).forEach(r -> gestion.confirmar(r.reservaId(), UUID.randomUUID()));

            assertThat(contar(jdbc, "SELECT count(*) FROM inventario.asientos_evento WHERE estado = 'VENDIDO'"))
                    .isEqualTo(VENDIDAS);
            try (Connection conexion = fuente.getConnection()) {
                assertThat(Auditoria.filas(conexion)).isEmpty();
            }
        }
    }

    /** solicitudes arma los intentos de todos los asientos, cada uno con su comprador, mezclados siempre igual */
    private static List<ReservarAsiento.Solicitud> solicitudes(String eventoId, List<DatosAsiento> datos) {
        List<ReservarAsiento.Solicitud> solicitudes = new ArrayList<>();
        for (DatosAsiento asiento : datos) {
            for (int intento = 0; intento < INTENTOS_POR_ASIENTO; intento++) {
                int numero = solicitudes.size();
                solicitudes.add(new ReservarAsiento.Solicitud(
                        "comprador-" + numero, eventoId, asiento.asientoId(), "solicitud-" + numero));
            }
        }
        Collections.shuffle(solicitudes, new Random(1));
        return solicitudes;
    }

    /** lanzarAlMismoTiempo espera a que todos los hilos estén listos, los suelta juntos e imprime cuánto tardaron */
    private static List<Object> lanzarAlMismoTiempo(
            ReservarAsiento reservar, List<ReservarAsiento.Solicitud> solicitudes) throws Exception {
        CountDownLatch listos = new CountDownLatch(solicitudes.size());
        CountDownLatch salida = new CountDownLatch(1);
        List<Future<Object>> futuros = new ArrayList<>();
        List<Object> resultados = new ArrayList<>();
        try (ExecutorService hilos = Executors.newFixedThreadPool(solicitudes.size())) {
            for (ReservarAsiento.Solicitud solicitud : solicitudes) {
                futuros.add(hilos.submit(() -> {
                    listos.countDown();
                    salida.await();
                    try {
                        return reservar.ejecutar(solicitud);
                    } catch (RuntimeException falla) {
                        return falla;
                    }
                }));
            }
            listos.await();
            long inicio = System.nanoTime();
            salida.countDown();
            for (Future<Object> futuro : futuros) {
                resultados.add(futuro.get());
            }
            System.out.printf("%d solicitudes simultáneas por %d asientos en %d ms%n",
                    solicitudes.size(), solicitudes.size() / INTENTOS_POR_ASIENTO,
                    (System.nanoTime() - inicio) / 1_000_000);
        }
        return resultados;
    }

    /** clase resume un resultado como OK, el motivo del rechazo o la falla inesperada */
    private static String clase(Object resultado) {
        if (resultado instanceof Reserva) {
            return "OK";
        }
        if (resultado instanceof ErrorInventario error) {
            return error.motivo().name();
        }
        return "ERROR " + resultado;
    }

    /** contar ejecuta una consulta que devuelve un solo número */
    private static long contar(JdbcClient jdbc, String consulta) {
        return jdbc.sql(consulta).query(Long.class).single();
    }
}
