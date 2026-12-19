package ticketera.catalogo.aplicacion;

import java.util.List;
import ticketera.catalogo.dominio.Asiento;

/** RepositorioCatalogo es el puerto de lectura de los datos de Catálogo */
public interface RepositorioCatalogo {

    /** listarEventos devuelve todos los eventos con sus zonas y precios, o una lista vacía */
    List<EventoConPrecios> listarEventos();

    /** listarAsientosDeEvento devuelve los asientos del lugar en las zonas que el evento tiene a la venta */
    List<Asiento> listarAsientosDeEvento(String eventoId);
}
