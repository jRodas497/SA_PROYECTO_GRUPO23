package ticketera.inventario.aplicacion.puertos;

import java.util.function.Supplier;

/**
 * Ejecuta un trabajo en una transacción del esquema inventario: o se guarda todo (estado y Outbox) o nada.
 * Si el trabajo lanza una excepción, la transacción se revierte.
 */
public interface Transacciones {

    <T> T ejecutar(Supplier<T> trabajo);
}
