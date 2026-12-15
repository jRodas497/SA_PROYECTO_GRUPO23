package ticketera.inventario.dominio;

/** Estado de un asiento en un evento. Solo DISPONIBLE no apunta a una reserva. */
public enum EstadoAsiento {
    DISPONIBLE,
    RESERVADO,
    VENDIDO
}
