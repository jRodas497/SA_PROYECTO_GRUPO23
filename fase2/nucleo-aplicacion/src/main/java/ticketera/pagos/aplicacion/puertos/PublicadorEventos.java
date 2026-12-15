package ticketera.pagos.aplicacion.puertos;

import ticketera.pagos.dominio.EventoPagos;

/**
 * Registra un evento en la Outbox de Pagos, dentro de la transacción en curso.
 * No publica en Kafka: eso lo hace el publicador de Plataforma después del commit.
 */
public interface PublicadorEventos {

    void registrar(EventoPagos evento);
}
