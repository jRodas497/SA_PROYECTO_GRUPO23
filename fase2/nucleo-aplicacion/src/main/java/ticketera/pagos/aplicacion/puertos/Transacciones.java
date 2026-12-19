package ticketera.pagos.aplicacion.puertos;

import java.util.function.Supplier;

/** Ejecuta un trabajo en una transacción del esquema pagos: el pago y su evento se guardan juntos o no se guardan. */
public interface Transacciones {

    <T> T ejecutar(Supplier<T> trabajo);
}
