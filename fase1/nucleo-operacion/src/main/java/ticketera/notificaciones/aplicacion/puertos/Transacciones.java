package ticketera.notificaciones.aplicacion.puertos;

import java.util.function.Supplier;

/** Ejecuta un trabajo en una transacción del esquema notificaciones: o se guarda todo (boleto y Outbox) o nada */
public interface Transacciones {

    <T> T ejecutar(Supplier<T> trabajo);
}
