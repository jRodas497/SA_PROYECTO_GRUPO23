package ticketera.inventario.aplicacion;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;

/** DistribucionDeEventosTest comprueba las cantidades y los ids de la distribución con la que se siembra */
class DistribucionDeEventosTest {

    /** cadaEventoTieneSusAsientosSinRepetidos verifica 72 asientos en los tres primeros eventos y 1,000 en la final */
    @Test
    void cadaEventoTieneSusAsientosSinRepetidos() {
        assertThat(DistribucionDeEventos.EVENTOS)
                .extracting(e -> e.asientos().size())
                .containsExactly(72, 72, 72, 1000);
        assertThat(DistribucionDeEventos.EVENTOS).allSatisfy(evento ->
                assertThat(evento.asientos()).extracting(DatosAsiento::asientoId).doesNotHaveDuplicates());
    }

    /** elIdNoCambiaLosBitsDelMd5 compara con un id conocido de Catálogo, que no es un UUID con versión */
    @Test
    void elIdNoCambiaLosBitsDelMd5() {
        assertThat(DistribucionDeEventos.asientoId("cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb",
                "b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d", "P", "1", 1))
                .isEqualTo("b681796d-f802-6bbd-6bd6-e80c50db6ed7");
    }

    /** losEventosDelMismoLugarCompartenLosIds verifica que el id depende del puesto y no del evento */
    @Test
    void losEventosDelMismoLugarCompartenLosIds() {
        List<DatosAsiento> primero = DistribucionDeEventos.EVENTOS.get(0).asientos();

        assertThat(DistribucionDeEventos.EVENTOS.get(1).asientos()).isEqualTo(primero);
        assertThat(DistribucionDeEventos.EVENTOS.get(2).asientos()).isEqualTo(primero);
    }
}
