package ticketera.inventario.aplicacion;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento.Solicitud;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.Reserva;
import ticketera.plataforma.seguridad.RegistroCapturado;

/** ExpirarReservasConFallasTest comprueba el registro, el aviso y la cuenta de fallas cuando una reserva no expira */
class ExpirarReservasConFallasTest {

    private final InventarioEnMemoria memoria = new InventarioEnMemoria();
    private final RelojControlable reloj = new RelojControlable(Instant.parse("2026-12-12T20:00:00Z"));
    private final ReservasConGancho reservas = new ReservasConGancho(memoria);
    private final ExpirarReservas expirar = new ExpirarReservas(memoria, reservas, memoria, memoria, reloj);
    private final Set<UUID> rotas = ConcurrentHashMap.newKeySet();
    private RegistroCapturado registro;
    private Reserva primera;
    private Reserva segunda;

    /** dosReservasVencidas deja dos reservas pasadas de tiempo y empieza a capturar el registro */
    @BeforeEach
    void dosReservasVencidas() {
        new InicializarAsientos(memoria, memoria).ejecutar("evento-1", List.of(
                new DatosAsiento("A-1-1", "zona-a", "A", "1", 1),
                new DatosAsiento("A-1-2", "zona-a", "A", "1", 2)));
        ReservarAsiento reservar = new ReservarAsiento(memoria, memoria, memoria, memoria, reloj);
        primera = reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));
        segunda = reservar.ejecutar(new Solicitud("comprador-2", "evento-1", "A-1-2", "req-2"));
        reloj.avanzar(Duration.ofMinutes(10));
        reservas.antesDeExpirar = reservaId -> {
            if (rotas.contains(reservaId)) {
                throw new IllegalStateException("la reserva no se puede expirar");
            }
        };
        registro = new RegistroCapturado(ExpirarReservas.class.getName());
    }

    /** soltarRegistro deja de capturar */
    @AfterEach
    void soltarRegistro() {
        registro.close();
    }

    /** unaFallaQuedaEnElRegistroYElLoteSigue verifica que la otra reserva expira en el mismo ciclo */
    @Test
    void unaFallaQuedaEnElRegistroYElLoteSigue() {
        rotas.add(primera.reservaId());

        assertThat(expirar.ejecutar()).isEqualTo(1);

        assertThat(memoria.buscar(segunda.reservaId()).orElseThrow().estado()).isEqualTo(EstadoReserva.EXPIRADA);
        assertThat(registro.eventos(Level.ERROR)).singleElement().satisfies(evento -> {
            assertThat(evento.getFormattedMessage()).contains(primera.reservaId().toString());
            assertThat(evento.getThrowableProxy().getMessage()).isEqualTo("la reserva no se puede expirar");
        });
        assertThat(registro.eventos(Level.WARN)).isEmpty();
    }

    /** laMismaFallaEnCiclosSeguidosAvisa verifica que el aviso empieza en el segundo ciclo y lleva la cuenta */
    @Test
    void laMismaFallaEnCiclosSeguidosAvisa() {
        rotas.add(primera.reservaId());

        expirar.ejecutar();
        expirar.ejecutar();
        expirar.ejecutar();

        assertThat(registro.eventos(Level.ERROR)).hasSize(3);
        assertThat(registro.eventos(Level.WARN))
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly(
                        "La reserva " + primera.reservaId() + " lleva 2 ciclos seguidos sin poder expirar",
                        "La reserva " + primera.reservaId() + " lleva 3 ciclos seguidos sin poder expirar");
    }

    /** unaReservaQueExpiraSaleDeLaCuenta verifica que la cuenta no guarda reservas resueltas */
    @Test
    void unaReservaQueExpiraSaleDeLaCuenta() {
        rotas.add(primera.reservaId());
        expirar.ejecutar();
        assertThat(expirar.reservasConFallas()).isEqualTo(1);

        rotas.clear();

        assertThat(expirar.ejecutar()).isEqualTo(1);
        assertThat(expirar.reservasConFallas()).isZero();
    }

    /** unaReservaQueDejaElLoteSaleDeLaCuenta verifica que, si vuelve, empieza de nuevo y sin aviso */
    @Test
    void unaReservaQueDejaElLoteSaleDeLaCuenta() {
        rotas.add(primera.reservaId());
        expirar.ejecutar();

        reservas.ocultas = primera.reservaId()::equals;
        expirar.ejecutar();
        assertThat(expirar.reservasConFallas()).isZero();

        reservas.ocultas = reservaId -> false;
        expirar.ejecutar();
        assertThat(registro.eventos(Level.WARN)).isEmpty();
    }
}
