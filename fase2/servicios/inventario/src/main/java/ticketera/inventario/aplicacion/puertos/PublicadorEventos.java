package ticketera.inventario.aplicacion.puertos;

import ticketera.inventario.dominio.EventoInventario;

/**
 * Registra un evento en la Outbox de Inventario, dentro de la transacción en curso.
 * No publica en Kafka: eso lo hace el relay, el publicador de la outbox, después del commit.
 */
public interface PublicadorEventos {

    void registrar(EventoInventario evento);
}
