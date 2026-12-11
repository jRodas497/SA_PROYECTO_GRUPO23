package ticketera.inventario.dominio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReservaTest {

    private final Instant t0 = Instant.parse("2026-12-12T20:00:00Z");
    private final UUID ordenA = UUID.randomUUID();
    private final UUID ordenB = UUID.randomUUID();

    private Reserva nueva() {
        return Reserva.nueva(UUID.randomUUID(), "comprador-1", "req-1", "evento-1", "A-1-1", "zona-a", t0);
    }

    @Test
    void unaReservaNuevaEstaActivaYVenceEnDiezMinutos() {
        Reserva reserva = nueva();

        assertThat(reserva.estado()).isEqualTo(EstadoReserva.ACTIVA);
        assertThat(reserva.expiresAt()).isEqualTo(t0.plus(Duration.ofMinutes(10)));
        assertThat(reserva.ordenId()).isNull();
    }

    @Test
    void esVigenteHastaJustoAntesDeVencer() {
        Reserva reserva = nueva();

        assertThat(reserva.vigente(t0.plus(Duration.ofMinutes(10)).minusMillis(1))).isTrue();
        assertThat(reserva.vigente(reserva.expiresAt())).isFalse();
        assertThat(reserva.vencida(reserva.expiresAt())).isTrue();
    }

    @Test
    void confirmarUnaReservaVigenteLaAsociaALaOrden() {
        Reserva confirmada = nueva().confirmar(ordenA, t0.plusSeconds(60));

        assertThat(confirmada.estado()).isEqualTo(EstadoReserva.CONFIRMADA);
        assertThat(confirmada.ordenId()).isEqualTo(ordenA);
    }

    @Test
    void noSeConfirmaUnaReservaVencida() {
        Reserva reserva = nueva();

        assertThatThrownBy(() -> reserva.confirmar(ordenA, reserva.expiresAt()))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.RESERVA_NO_VIGENTE);
    }

    @Test
    void confirmarDosVecesConLaMismaOrdenEsIdempotente() {
        Reserva confirmada = nueva().confirmar(ordenA, t0.plusSeconds(60));

        // El orquestador puede repetir el paso después de un reinicio, incluso con la reserva ya vencida.
        assertThat(confirmada.confirmar(ordenA, t0.plus(Duration.ofHours(1)))).isEqualTo(confirmada);
        assertThatThrownBy(() -> confirmada.confirmar(ordenB, t0.plusSeconds(90)))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.RESERVA_NO_VIGENTE);
    }

    @Test
    void soloExpiraUnaReservaActivaYVencida() {
        Reserva reserva = nueva();

        assertThat(reserva.expirar(reserva.expiresAt()).estado()).isEqualTo(EstadoReserva.EXPIRADA);
        assertThatThrownBy(() -> reserva.expirar(t0.plusSeconds(60)))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.TRANSICION_INVALIDA);
    }

    @Test
    void liberarEsIdempotentePeroNoDeshaceUnaCompra() {
        Reserva liberada = nueva().liberar();

        assertThat(liberada.estado()).isEqualTo(EstadoReserva.LIBERADA);
        assertThat(liberada.liberar()).isEqualTo(liberada);
        Reserva expirada = nueva().expirar(t0.plus(Duration.ofMinutes(10)));
        assertThat(expirada.liberar()).isEqualTo(expirada);
        Reserva confirmada = nueva().confirmar(ordenA, t0);
        assertThatThrownBy(confirmada::liberar)
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.TRANSICION_INVALIDA);
    }

    @Test
    void sabeAQuienPertenece() {
        assertThat(nueva().perteneceA("comprador-1")).isTrue();
        assertThat(nueva().perteneceA("comprador-2")).isFalse();
    }

    @Test
    void rechazaDatosVacios() {
        assertThatThrownBy(() -> Reserva.nueva(UUID.randomUUID(), "", "req-1", "evento-1", "A-1-1", "zona-a", t0))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.ARGUMENTO_INVALIDO);
        assertThatThrownBy(() -> Reserva.nueva(UUID.randomUUID(), "comprador-1", null, "evento-1", "A-1-1", "zona-a", t0))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.ARGUMENTO_INVALIDO);
    }

    @Test
    void losEventosCopianLosDatosDeLaReserva() {
        Reserva reserva = nueva();

        ReservaCreada creada = ReservaCreada.de(reserva);
        ReservaExpirada expirada = ReservaExpirada.de(reserva, reserva.expiresAt());

        assertThat(creada.reservaId()).isEqualTo(reserva.reservaId());
        assertThat(creada.zonaId()).isEqualTo("zona-a");
        assertThat(creada.expiresAt()).isEqualTo(reserva.expiresAt());
        assertThat(creada.ocurridoEn()).isEqualTo(t0);
        assertThat(expirada.asientoId()).isEqualTo("A-1-1");
        assertThat(expirada.ocurridoEn()).isEqualTo(reserva.expiresAt());
    }
}
