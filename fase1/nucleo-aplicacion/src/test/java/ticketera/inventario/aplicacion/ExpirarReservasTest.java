package ticketera.inventario.aplicacion;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento.Solicitud;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.Reserva;
import ticketera.inventario.dominio.ReservaExpirada;

class ExpirarReservasTest {

    private final InventarioEnMemoria memoria = new InventarioEnMemoria();
    private final RelojControlable reloj = new RelojControlable(Instant.parse("2026-12-12T20:00:00Z"));
    private final ReservarAsiento reservar = new ReservarAsiento(memoria, memoria, memoria, memoria, reloj);
    private final ExpirarReservas expirar = new ExpirarReservas(memoria, memoria, memoria, memoria, reloj);

    @BeforeEach
    void estadio() {
        new InicializarAsientos(memoria, memoria).ejecutar("evento-1", List.of(
                new DatosAsiento("A-1-1", "zona-a", "A", "1", 1),
                new DatosAsiento("A-1-2", "zona-a", "A", "1", 2)));
    }

    @Test
    void expiraLasReservasVencidasLiberaElAsientoYPublicaReservaExpirada() {
        Reserva reserva = reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));
        reloj.avanzar(Duration.ofMinutes(10));

        assertThat(expirar.ejecutar()).isEqualTo(1);

        assertThat(memoria.buscar(reserva.reservaId()).orElseThrow().estado()).isEqualTo(EstadoReserva.EXPIRADA);
        assertThat(memoria.buscar("evento-1", "A-1-1").orElseThrow().estado()).isEqualTo(EstadoAsiento.DISPONIBLE);
        assertThat(memoria.eventos).contains(ReservaExpirada.de(reserva, reloj.instant()));
    }

    @Test
    void noTocaLasReservasVigentes() {
        reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));
        reloj.avanzar(Duration.ofMinutes(9));

        assertThat(expirar.ejecutar()).isZero();
        assertThat(memoria.buscar("evento-1", "A-1-1").orElseThrow().estado()).isEqualTo(EstadoAsiento.RESERVADO);
    }

    @Test
    void unaSegundaPasadaNoLiberaLaReservaNuevaDelMismoAsiento() {
        reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));
        reloj.avanzar(Duration.ofMinutes(10));
        expirar.ejecutar();
        Reserva nueva = reservar.ejecutar(new Solicitud("comprador-2", "evento-1", "A-1-1", "req-2"));

        assertThat(expirar.ejecutar()).isZero();

        assertThat(memoria.buscar("evento-1", "A-1-1").orElseThrow().reservaId()).isEqualTo(nueva.reservaId());
        assertThat(memoria.eventos.stream().filter(ReservaExpirada.class::isInstance)).hasSize(1);
    }
}
