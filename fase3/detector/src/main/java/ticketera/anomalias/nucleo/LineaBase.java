package ticketera.anomalias.nucleo;

import java.util.List;

/**
 * Lo que se sabe de un servicio cuando funciona bien. El bosque no se guarda: se vuelve a construir con estas lecturas y
 * la semilla, así que el artefacto se puede leer y el resultado es el mismo en cualquier máquina.
 *
 * @param umbral   puntaje a partir del cual una lectura es anómala
 * @param lecturas historial normal, en orden; null marca un hueco sin datos
 */
public record LineaBase(double umbral, List<Senales> lecturas) {
}
