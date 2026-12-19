package ticketera.inventario.aplicacion.puertos;

import ticketera.inventario.dominio.EventoInventario;

/**
 * PublicadorEventos registra un evento en la Outbox de Inventario, dentro de la transacción en curso; no publica en
 * Kafka, eso lo hace el relay de Plataforma después del commit
 */
public interface PublicadorEventos {

    void registrar(EventoInventario evento);
}
