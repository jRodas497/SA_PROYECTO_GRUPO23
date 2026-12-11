package ticketera.inventario.aplicacion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.GestionReservas.ResultadoConfirmacion;
import ticketera.inventario.aplicacion.GestionReservas.ResultadoLiberacion;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento.Solicitud;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.EstadoReserva;
import ticketera.inventario.dominio.Reserva;

/** Los puertos que usa el orquestador de Órdenes: reserva vigente, confirmar y liberar. */
class GestionReservasTest {

    private final InventarioEnMemoria memoria = new InventarioEnMemoria();
    private final RelojControlable reloj = new RelojControlable(Instant.parse("2026-12-12T20:00:00Z"));
    private final GestionReservas gestion = new GestionReservas(memoria, memoria, memoria, reloj);
    private final UUID orden = UUID.randomUUID();
    private Reserva reserva;

    @BeforeEach
    void reservaActiva() {
        new InicializarAsientos(memoria, memoria).ejecutar("evento-1",
                List.of(new DatosAsiento("A-1-1", "zona-a", "A", "1", 1)));
        reserva = new ReservarAsiento(memoria, memoria, memoria, memoria, reloj)
                .ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));
    }

    private EstadoAsiento estadoAsiento() {
        return memoria.buscar("evento-1", "A-1-1").orElseThrow().estado();
    }

    private EstadoReserva estadoReserva() {
        return memoria.buscar(reserva.reservaId()).orElseThrow().estado();
    }

    @Test
    void elDuenoObtieneSuReservaVigenteConZonaYVencimiento() {
        var vigente = gestion.obtenerVigente(reserva.reservaId(), "comprador-1");

        assertThat(vigente.zonaId()).isEqualTo("zona-a");
        assertThat(vigente.expiresAt()).isEqualTo(reserva.expiresAt());
    }

    @Test
    void otroCompradorNoVeLaReserva() {
        assertThatThrownBy(() -> gestion.obtenerVigente(reserva.reservaId(), "comprador-2"))
                .extracting("motivo").isEqualTo(Motivo.NO_ENCONTRADO);
    }

    @Test
    void unaReservaVencidaNoSirveParaCrearOrden() {
        reloj.avanzar(Duration.ofMinutes(10));

        assertThatThrownBy(() -> gestion.obtenerVigente(reserva.reservaId(), "comprador-1"))
                .extracting("motivo").isEqualTo(Motivo.RESERVA_NO_VIGENTE);
    }

    @Test
    void confirmarVendeElAsientoYRepetirloNoCambiaNada() {
        assertThat(gestion.confirmar(reserva.reservaId(), orden)).isEqualTo(ResultadoConfirmacion.CONFIRMADA);
        reloj.avanzar(Duration.ofMinutes(30));

        assertThat(gestion.confirmar(reserva.reservaId(), orden)).isEqualTo(ResultadoConfirmacion.CONFIRMADA);
        assertThat(estadoAsiento()).isEqualTo(EstadoAsiento.VENDIDO);
        assertThat(estadoReserva()).isEqualTo(EstadoReserva.CONFIRMADA);
    }

    @Test
    void unPagoTardioNoConfirmaUnaReservaVencida() {
        reloj.avanzar(Duration.ofMinutes(11));

        assertThat(gestion.confirmar(reserva.reservaId(), orden)).isEqualTo(ResultadoConfirmacion.NO_VIGENTE);
        assertThat(estadoAsiento()).isNotEqualTo(EstadoAsiento.VENDIDO);
    }

    @Test
    void otraOrdenNoPuedeConfirmarUnaReservaYaConfirmada() {
        gestion.confirmar(reserva.reservaId(), orden);

        assertThat(gestion.confirmar(reserva.reservaId(), UUID.randomUUID()))
                .isEqualTo(ResultadoConfirmacion.NO_VIGENTE);
    }

    @Test
    void liberarDevuelveElAsientoYEsIdempotente() {
        assertThat(gestion.liberar(reserva.reservaId())).isEqualTo(ResultadoLiberacion.LIBERADA);
        assertThat(gestion.liberar(reserva.reservaId())).isEqualTo(ResultadoLiberacion.YA_LIBRE);

        assertThat(estadoAsiento()).isEqualTo(EstadoAsiento.DISPONIBLE);
        assertThat(estadoReserva()).isEqualTo(EstadoReserva.LIBERADA);
    }

    @Test
    void noSeLiberaUnAsientoYaVendido() {
        gestion.confirmar(reserva.reservaId(), orden);

        assertThatThrownBy(() -> gestion.liberar(reserva.reservaId()))
                .extracting("motivo").isEqualTo(Motivo.TRANSICION_INVALIDA);
        assertThat(estadoAsiento()).isEqualTo(EstadoAsiento.VENDIDO);
    }

    @Test
    void unaReservaQueNoExisteDaNoEncontrado() {
        assertThatThrownBy(() -> gestion.confirmar(UUID.randomUUID(), orden))
                .extracting("motivo").isEqualTo(Motivo.NO_ENCONTRADO);
    }
}
