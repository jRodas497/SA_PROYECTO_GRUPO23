package ticketera.inventario.aplicacion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento.Solicitud;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.Reserva;
import ticketera.inventario.dominio.ReservaCreada;

class ReservarAsientoTest {

    private final InventarioEnMemoria memoria = new InventarioEnMemoria();
    private final RelojControlable reloj = new RelojControlable(Instant.parse("2026-12-12T20:00:00Z"));
    private final ReservarAsiento reservar = new ReservarAsiento(memoria, memoria, memoria, memoria, reloj);

    @BeforeEach
    void estadio() {
        new InicializarAsientos(memoria, memoria).ejecutar("evento-1", List.of(
                new DatosAsiento("A-1-1", "zona-a", "A", "1", 1),
                new DatosAsiento("A-1-2", "zona-a", "A", "1", 2)));
    }

    @Test
    void reservaUnAsientoDisponibleDuranteDiezMinutos() {
        Reserva reserva = reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));

        assertThat(reserva.estado()).isEqualTo(EstadoReserva.ACTIVA);
        assertThat(reserva.zonaId()).isEqualTo("zona-a");
        assertThat(reserva.expiresAt()).isEqualTo(reloj.instant().plus(Duration.ofMinutes(10)));
        assertThat(memoria.buscar("evento-1", "A-1-1")).get()
                .returns(EstadoAsiento.RESERVADO, a -> a.estado())
                .returns(reserva.reservaId(), a -> a.reservaId());
        assertThat(memoria.eventos).containsExactly(ReservaCreada.de(reserva));
    }

    @Test
    void elSegundoCompradorRecibeAsientoNoDisponible() {
        reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));

        assertThatThrownBy(() -> reservar.ejecutar(new Solicitud("comprador-2", "evento-1", "A-1-1", "req-9")))
                .extracting("motivo").isEqualTo(Motivo.ASIENTO_NO_DISPONIBLE);
        assertThat(memoria.eventos).hasSize(1);
    }

    @Test
    void unReintentoConElMismoRequestIdDevuelveLaMismaReserva() {
        Reserva primera = reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));
        reloj.avanzar(Duration.ofSeconds(5));

        Reserva reintento = reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));

        assertThat(reintento).isEqualTo(primera);
        assertThat(memoria.eventos).hasSize(1);
    }

    @Test
    void noSeReusaUnRequestIdParaOtroAsiento() {
        reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));

        assertThatThrownBy(() -> reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-2", "req-1")))
                .extracting("motivo").isEqualTo(Motivo.ARGUMENTO_INVALIDO);
        assertThat(memoria.buscar("evento-1", "A-1-2")).get()
                .returns(EstadoAsiento.DISPONIBLE, a -> a.estado());
    }

    @Test
    void unAsientoQueNoExisteEnElEventoDaNoEncontrado() {
        assertThatThrownBy(() -> reservar.ejecutar(new Solicitud("comprador-1", "evento-2", "A-1-1", "req-1")))
                .extracting("motivo").isEqualTo(Motivo.NO_ENCONTRADO);
    }

    @Test
    void rechazaCamposVacios() {
        assertThatThrownBy(() -> reservar.ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", " ")))
                .extracting("motivo").isEqualTo(Motivo.ARGUMENTO_INVALIDO);
        assertThatThrownBy(() -> reservar.ejecutar(new Solicitud(null, "evento-1", "A-1-1", "req-1")))
                .extracting("motivo").isEqualTo(Motivo.ARGUMENTO_INVALIDO);
    }
}
