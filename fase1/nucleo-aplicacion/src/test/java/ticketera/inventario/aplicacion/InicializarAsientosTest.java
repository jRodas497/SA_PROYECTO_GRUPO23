package ticketera.inventario.aplicacion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;
import ticketera.inventario.aplicacion.ReservarAsiento.Solicitud;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.inventario.dominio.EstadoAsiento;

/** Puertos para la semilla del estadio (Integrante 1) y para la disponibilidad que muestra Catálogo. */
class InicializarAsientosTest {

    private final InventarioEnMemoria memoria = new InventarioEnMemoria();
    private final InicializarAsientos inicializar = new InicializarAsientos(memoria, memoria);
    private final ConsultarDisponibilidad consultar = new ConsultarDisponibilidad(memoria);
    private final List<DatosAsiento> tresAsientos = List.of(
            new DatosAsiento("A-1-1", "zona-a", "A", "1", 1),
            new DatosAsiento("A-1-2", "zona-a", "A", "1", 2),
            new DatosAsiento("B-1-1", "zona-b", "B", "1", 1));

    @Test
    void creaLosAsientosDisponiblesYRepetirLaSemillaNoDuplica() {
        assertThat(inicializar.ejecutar("evento-1", tresAsientos)).isEqualTo(3);
        assertThat(inicializar.ejecutar("evento-1", tresAsientos)).isZero();

        assertThat(consultar.asientos("evento-1"))
                .hasSize(3)
                .allMatch(a -> a.estado() == EstadoAsiento.DISPONIBLE);
    }

    @Test
    void elMismoAsientoFisicoSeUsaEnOtroEvento() {
        inicializar.ejecutar("evento-1", tresAsientos);

        assertThat(inicializar.ejecutar("evento-2", tresAsientos)).isEqualTo(3);
    }

    @Test
    void rechazaUnaListaConAsientosRepetidos() {
        List<DatosAsiento> repetidos = List.of(tresAsientos.get(0), tresAsientos.get(0));

        assertThatThrownBy(() -> inicializar.ejecutar("evento-1", repetidos))
                .extracting("motivo").isEqualTo(Motivo.ARGUMENTO_INVALIDO);
        assertThat(consultar.asientos("evento-1")).isEmpty();
    }

    @Test
    void cuentaLosDisponiblesPorZona() {
        inicializar.ejecutar("evento-1", tresAsientos);
        new ReservarAsiento(memoria, memoria, memoria, memoria, new RelojControlable(Instant.EPOCH))
                .ejecutar(new Solicitud("comprador-1", "evento-1", "A-1-1", "req-1"));

        assertThat(consultar.disponiblesPorZona("evento-1")).isEqualTo(Map.of("zona-a", 1L, "zona-b", 1L));
    }
}
