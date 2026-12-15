package ticketera.notificaciones.adaptador.persistencia;

import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ticketera.notificaciones.aplicacion.puertos.Transacciones;

/** Transacción de Spring sobre el DataSource del monolito */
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
