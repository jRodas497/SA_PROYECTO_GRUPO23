package ticketera.plataforma.outbox;

import java.time.Duration;

/** ResumenDePendientes dice cuántas filas faltan por publicar en una tabla y cuánto lleva esperando la más antigua */
public record ResumenDePendientes(int cantidad, Duration antiguedad) {
}
