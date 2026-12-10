package ticketera.catalogo.aplicacion;

import java.util.List;
import ticketera.catalogo.dominio.Asiento;
import ticketera.catalogo.dominio.Requerido;

/** ListarAsientosDeEvento es el caso de uso que consulta los asientos físicos que corresponden a un evento */
public class ListarAsientosDeEvento {

    private final RepositorioCatalogo repositorio;

    /** ListarAsientosDeEvento recibe el repositorio del que lee los asientos */
    public ListarAsientosDeEvento(RepositorioCatalogo repositorio) {
        this.repositorio = Requerido.valor(repositorio, "repositorio");
    }

    /** ejecutar devuelve los asientos del evento, o una lista vacía si el evento no existe */
    public List<Asiento> ejecutar(String eventoId) {
        return repositorio.listarAsientosDeEvento(Requerido.texto(eventoId, "id del evento"));
    }
}
