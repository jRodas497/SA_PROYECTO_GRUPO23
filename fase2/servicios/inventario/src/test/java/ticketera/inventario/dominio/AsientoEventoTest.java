package ticketera.inventario.dominio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class AsientoEventoTest {

    private final UUID reservaA = UUID.randomUUID();
    private final UUID reservaB = UUID.randomUUID();

    private AsientoEvento disponible() {
        return AsientoEvento.disponible("evento-1", "A-1-1", "zona-a", "A", "1", 1);
    }

    @Test
    void unAsientoNuevoEstaDisponibleYSinReserva() {
        AsientoEvento asiento = disponible();

        assertThat(asiento.estado()).isEqualTo(EstadoAsiento.DISPONIBLE);
        assertThat(asiento.reservaId()).isNull();
    }

    @Test
    void reservarUnAsientoDisponibleLoApuntaALaReserva() {
        AsientoEvento reservado = disponible().reservar(reservaA);

        assertThat(reservado.estado()).isEqualTo(EstadoAsiento.RESERVADO);
        assertThat(reservado.reservaId()).isEqualTo(reservaA);
    }

    @Test
    void noSePuedeReservarUnAsientoYaReservado() {
        AsientoEvento reservado = disponible().reservar(reservaA);

        assertThatThrownBy(() -> reservado.reservar(reservaB))
                .isInstanceOf(ErrorInventario.class)
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.ASIENTO_NO_DISPONIBLE);
    }

    @Test
    void noSePuedeReservarUnAsientoVendido() {
        AsientoEvento vendido = disponible().reservar(reservaA).vender(reservaA);

        assertThatThrownBy(() -> vendido.reservar(reservaB))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.ASIENTO_NO_DISPONIBLE);
    }

    @Test
    void venderExigeQueElAsientoEsteReservadoPorEsaReserva() {
        AsientoEvento reservado = disponible().reservar(reservaA);

        assertThat(reservado.vender(reservaA).estado()).isEqualTo(EstadoAsiento.VENDIDO);
        assertThatThrownBy(() -> reservado.vender(reservaB))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.TRANSICION_INVALIDA);
        assertThatThrownBy(() -> disponible().vender(reservaA))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.TRANSICION_INVALIDA);
    }

    @Test
    void venderDosVecesConLaMismaReservaNoCambiaNada() {
        AsientoEvento vendido = disponible().reservar(reservaA).vender(reservaA);

        assertThat(vendido.vender(reservaA)).isEqualTo(vendido);
    }

    @Test
    void liberarConLaReservaDuenaDejaElAsientoDisponible() {
        AsientoEvento libre = disponible().reservar(reservaA).liberar(reservaA);

        assertThat(libre.estado()).isEqualTo(EstadoAsiento.DISPONIBLE);
        assertThat(libre.reservaId()).isNull();
    }

    @Test
    void liberarConOtraReservaNoTocaElAsiento() {
        // Una expiración atrasada de A no puede liberar el asiento que ya tomó B.
        AsientoEvento deB = disponible().reservar(reservaB);

        assertThat(deB.liberar(reservaA)).isEqualTo(deB);
    }

    @Test
    void liberarUnAsientoVendidoNoLoDevuelveAlInventario() {
        AsientoEvento vendido = disponible().reservar(reservaA).vender(reservaA);

        assertThat(vendido.liberar(reservaA)).isEqualTo(vendido);
    }

    @Test
    void rechazaUnEstadoIncoherente() {
        assertThatThrownBy(() -> new AsientoEvento("evento-1", "A-1-1", "zona-a", "A", "1", 1,
                EstadoAsiento.RESERVADO, null))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.TRANSICION_INVALIDA);
        assertThatThrownBy(() -> new AsientoEvento("evento-1", "A-1-1", "zona-a", "A", "1", 1,
                EstadoAsiento.DISPONIBLE, reservaA))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.TRANSICION_INVALIDA);
    }

    @Test
    void rechazaDatosVaciosONumeroInvalido() {
        assertThatThrownBy(() -> AsientoEvento.disponible(" ", "A-1-1", "zona-a", "A", "1", 1))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.ARGUMENTO_INVALIDO);
        assertThatThrownBy(() -> AsientoEvento.disponible("evento-1", "A-1-1", "zona-a", "A", "1", 0))
                .extracting("motivo").isEqualTo(ErrorInventario.Motivo.ARGUMENTO_INVALIDO);
    }
}
