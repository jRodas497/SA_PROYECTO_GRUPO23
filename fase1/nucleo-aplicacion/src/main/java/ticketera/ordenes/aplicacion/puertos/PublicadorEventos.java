package ticketera.ordenes.aplicacion.puertos;

import ticketera.ordenes.dominio.OrdenCreada;

/**
 * Registra un evento en la Outbox de Órdenes, dentro de la transacción en curso.
 * No publica en Kafka: eso lo hace el publicador de Plataforma después del commit.
 */
public interface PublicadorEventos {

    void registrar(OrdenCreada evento);
}
