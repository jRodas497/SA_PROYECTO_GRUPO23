package ticketera.plataforma.observabilidad;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.dominio.AsientoEvento;

/** AsientosConMetricas envuelve la persistencia de los asientos para contar los que quedan vendidos */
public class AsientosConMetricas implements RepositorioAsientos {

    /** origen es la persistencia que hace el trabajo */
    private final RepositorioAsientos origen;

    /** vendidos cuenta desde que arrancó el proceso; el total histórico está en la base */
    private final Counter vendidos;

    /** AsientosConMetricas recibe la persistencia y el registro, y deja el contador publicado en cero */
    public AsientosConMetricas(RepositorioAsientos origen, MeterRegistry registro) {
        this.origen = origen;
        this.vendidos = Counter.builder("ticketera.asientos.vendidos")
                .description("Asientos que pasaron a VENDIDO desde que arrancó el servicio")
                .register(registro);
    }

    /** buscar delega en la persistencia */
    @Override
    public Optional<AsientoEvento> buscar(String eventoId, String asientoId) {
        return origen.buscar(eventoId, asientoId);
    }

    /** listar delega en la persistencia */
    @Override
    public List<AsientoEvento> listar(String eventoId) {
        return origen.listar(eventoId);
    }

    /** disponiblesPorZona delega en la persistencia */
    @Override
    public Map<String, Long> disponiblesPorZona(String eventoId) {
        return origen.disponiblesPorZona(eventoId);
    }

    /** insertarSiNoExisten delega en la persistencia */
    @Override
    public int insertarSiNoExisten(List<AsientoEvento> asientos) {
        return origen.insertarSiNoExisten(asientos);
    }

    /** reservarSiDisponible delega en la persistencia */
    @Override
    public boolean reservarSiDisponible(String eventoId, String asientoId, UUID reservaId) {
        return origen.reservarSiDisponible(eventoId, asientoId, reservaId);
    }

    /** venderSiReservadoPor vende el asiento y, solo si esta llamada lo cambió, lo cuenta cuando el cambio se guarda */
    @Override
    public boolean venderSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
        boolean vendido = origen.venderSiReservadoPor(eventoId, asientoId, reservaId);
        if (vendido) {
            contarAlGuardar();
        }
        return vendido;
    }

    /** liberarSiReservadoPor delega en la persistencia */
    @Override
    public boolean liberarSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
        return origen.liberarSiReservadoPor(eventoId, asientoId, reservaId);
    }

    /** contarAlGuardar suma después del commit de la transacción en curso, o de inmediato si no hay ninguna */
    private void contarAlGuardar() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            vendidos.increment();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            /** afterCommit suma el asiento que ya quedó guardado */
            @Override
            public void afterCommit() {
                vendidos.increment();
            }
        });
    }
}
