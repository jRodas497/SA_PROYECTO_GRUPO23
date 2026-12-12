package ticketera.inventario.dominio;

/** ACTIVA es el único estado que todavía puede cambiar; los demás son finales. */
public enum EstadoReserva {
    ACTIVA,
    CONFIRMADA,
    LIBERADA,
    EXPIRADA
}
