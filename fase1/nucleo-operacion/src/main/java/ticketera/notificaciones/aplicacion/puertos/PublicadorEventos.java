package ticketera.notificaciones.aplicacion.puertos;

import ticketera.notificaciones.dominio.BoletoEmitido;

/**
 * Registra el evento en la Outbox de Notificaciones, dentro de la transacción en curso.
 * No publica en Kafka: eso lo hace el relay de Plataforma después del commit.
 */
public interface PublicadorEventos {

    void registrar(BoletoEmitido evento);
}
