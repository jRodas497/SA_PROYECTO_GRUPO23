package ticketera.catalogo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.catalogo.adaptador.persistencia.RepositorioCatalogoJdbc;
import ticketera.catalogo.aplicacion.EventoConPrecios;
import ticketera.catalogo.aplicacion.ListarAsientosDeEvento;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.catalogo.dominio.Asiento;
import ticketera.plataforma.configuracion.MigracionesPorModulo;

/** CatalogoDeEjemploTest comprueba los eventos, precios y asientos que dejan las migraciones de Catálogo */
@Testcontainers(disabledWithoutDocker = true)
class CatalogoDeEjemploTest {

    /** POSTGRES es la base real de la prueba, con la misma imagen que usa la infraestructura */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** FINAL es el id del evento Final del Campeonato */
    private static final String FINAL = "96c49eac-1aa8-4494-b853-af2c516d5aad";

    /** ESTADIO_MAYOR es el id del lugar de la final */
    private static final String ESTADIO_MAYOR = "b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e";

    /** ZonaEsperada describe una zona de la final con su precio y su distribución */
    private record ZonaEsperada(String id, String nombre, long centavos, String seccion, int filas, int porFila) {
    }

    /** ZONAS_DE_LA_FINAL son las zonas de la final, de mayor a menor precio */
    private static final List<ZonaEsperada> ZONAS_DE_LA_FINAL = List.of(
            new ZonaEsperada("cf845a3c-a1fc-4388-b6ee-f1381dcbd19e", "Palco", 70_000, "P", 10, 10),
            new ZonaEsperada("e5a6e690-6293-4eaf-a541-2699ade21a24", "Platea", 30_000, "A", 15, 20),
            new ZonaEsperada("15616211-1cc7-4445-81ad-073b0d836b6a", "General", 12_000, "G", 20, 30));

    private static ListarEventos eventos;
    private static ListarAsientosDeEvento asientos;

    /** migrar crea el esquema como lo hace la infraestructura y aplica las migraciones de Catálogo */
    @BeforeAll
    static void migrar() throws SQLException {
        PGSimpleDataSource fuente = new PGSimpleDataSource();
        fuente.setUrl(POSTGRES.getJdbcUrl());
        fuente.setUser(POSTGRES.getUsername());
        fuente.setPassword(POSTGRES.getPassword());
        try (Connection conexion = fuente.getConnection(); Statement sentencia = conexion.createStatement()) {
            sentencia.execute("CREATE SCHEMA catalogo");
        }
        new MigracionesPorModulo(List.of("catalogo")).migrar(fuente);
        RepositorioCatalogoJdbc repositorio = new RepositorioCatalogoJdbc(JdbcClient.create(fuente));
        eventos = new ListarEventos(repositorio);
        asientos = new ListarAsientosDeEvento(repositorio);
    }

    /** laFinalVaDespuesDeLosTresEventosDeEjemplo verifica que la cartelera conserva su orden y suma la final */
    @Test
    void laFinalVaDespuesDeLosTresEventosDeEjemplo() {
        List<String> nombres = eventos.ejecutar().stream().map(e -> e.evento().nombre()).toList();

        assertEquals(List.of("Concierto de Apertura", "Clásico Nacional", "Festival de Verano",
                "Final del Campeonato"), nombres);
    }

    /** laFinalTieneSuLugarSuHoraYSusPrecios verifica la fecha en hora de Guatemala y el precio de cada zona */
    @Test
    void laFinalTieneSuLugarSuHoraYSusPrecios() {
        EventoConPrecios cartelera = eventos.ejecutar().getLast();

        assertEquals(FINAL, cartelera.evento().id());
        assertEquals(ESTADIO_MAYOR, cartelera.evento().lugar().id());
        assertEquals("Estadio Mayor", cartelera.evento().lugar().nombre());
        assertEquals(Instant.parse("2027-05-16T02:00:00Z"), cartelera.evento().fecha());
        assertEquals(
                ZONAS_DE_LA_FINAL.stream().map(z -> z.id() + " " + z.nombre() + " GTQ " + z.centavos()).toList(),
                cartelera.precios().stream()
                        .map(p -> p.zona().id() + " " + p.zona().nombre() + " " + p.precio().moneda() + " "
                                + p.precio().centavos())
                        .toList());
    }

    /** laFinalTieneMilAsientosRepartidosPorZona verifica sección, filas y números de cada zona, sin repetidos */
    @Test
    void laFinalTieneMilAsientosRepartidosPorZona() {
        List<Asiento> todos = asientos.ejecutar(FINAL);

        assertEquals(1000, todos.size());
        assertEquals(1000, new HashSet<>(todos.stream().map(Asiento::id).toList()).size());
        for (ZonaEsperada zona : ZONAS_DE_LA_FINAL) {
            List<Asiento> deLaZona = todos.stream().filter(a -> a.zonaId().equals(zona.id())).toList();
            Set<String> puestos = new HashSet<>(
                    deLaZona.stream().map(a -> a.seccion() + "-" + a.fila() + "-" + a.numero()).toList());

            assertEquals(zona.filas() * zona.porFila(), deLaZona.size(), zona.nombre());
            assertEquals(puestosDe(zona), puestos, zona.nombre());
        }
    }

    /** cadaIdSaleDeLaUbicacionDelAsiento recalcula en Java el id de todos los asientos de todos los eventos */
    @Test
    void cadaIdSaleDeLaUbicacionDelAsiento() {
        List<Asiento> todos = new ArrayList<>();
        eventos.ejecutar().forEach(e -> todos.addAll(asientos.ejecutar(e.evento().id())));

        assertEquals(3 * 72 + 1000, todos.size());
        for (Asiento a : todos) {
            assertEquals(idPorUbicacion(a), a.id());
        }
    }

    /** losEventosDeEjemploSiguenConSusAsientos verifica que la final no cambia los eventos anteriores */
    @Test
    void losEventosDeEjemploSiguenConSusAsientos() {
        for (EventoConPrecios cartelera : eventos.ejecutar().subList(0, 3)) {
            assertEquals(72, asientos.ejecutar(cartelera.evento().id()).size(), cartelera.evento().nombre());
        }
    }

    /** puestosDe arma las ubicaciones sección-fila-número que debe tener la zona */
    private static Set<String> puestosDe(ZonaEsperada zona) {
        Set<String> puestos = new HashSet<>();
        IntStream.rangeClosed(1, zona.filas()).forEach(fila -> IntStream.rangeClosed(1, zona.porFila())
                .forEach(numero -> puestos.add(zona.seccion() + "-" + fila + "-" + numero)));
        return puestos;
    }

    /** idPorUbicacion calcula el MD5 de lugar, zona, sección, fila y número, y lo escribe como UUID sin cambiar bits */
    private static String idPorUbicacion(Asiento a) {
        String ubicacion = String.join("|", a.lugarId(), a.zonaId(), a.seccion(), a.fila(), String.valueOf(a.numero()));
        try {
            ByteBuffer resumen = ByteBuffer.wrap(
                    MessageDigest.getInstance("MD5").digest(ubicacion.getBytes(StandardCharsets.UTF_8)));
            return new UUID(resumen.getLong(), resumen.getLong()).toString();
        } catch (NoSuchAlgorithmException sinMd5) {
            throw new IllegalStateException(sinMd5);
        }
    }
}
