package ticketera.ordenes.aplicacion.puertos;

import java.util.function.Supplier;

/**
 * Ejecuta un trabajo en una transacción del esquema ordenes: o se guarda todo (orden y Outbox) o nada.
 * Nunca abarca otro esquema: Inventario y Catálogo se consultan fuera de ella.
 */
public interface Transacciones {

    <T> T ejecutar(Supplier<T> trabajo);
}
