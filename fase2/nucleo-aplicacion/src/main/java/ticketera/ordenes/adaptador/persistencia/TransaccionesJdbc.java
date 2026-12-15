package ticketera.ordenes.adaptador.persistencia;

import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ticketera.ordenes.aplicacion.puertos.Transacciones;

/**
 * Transacción de Spring sobre el DataSource del monolito. Los adaptadores JdbcClient que corren dentro de
 * {@link #ejecutar} comparten la misma conexión, así que la orden y la Outbox se guardan juntas o no se guardan.
 */
public class TransaccionesJdbc implements Transacciones {

    private final TransactionTemplate plantilla;

    public TransaccionesJdbc(PlatformTransactionManager gestor) {
        this.plantilla = new TransactionTemplate(gestor);
    }

    @Override
    public <T> T ejecutar(Supplier<T> trabajo) {
        return plantilla.execute(estado -> trabajo.get());
    }
}
