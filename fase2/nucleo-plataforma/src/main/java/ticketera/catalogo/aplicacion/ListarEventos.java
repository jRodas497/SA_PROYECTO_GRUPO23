package ticketera.catalogo.aplicacion;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import ticketera.catalogo.dominio.Requerido;

/** ListarEventos es el caso de uso que consulta la cartelera completa, sin filtrar por fecha */
public class ListarEventos {

    /** POR_FECHA ordena por fecha ascendente y desempata por id para que el resultado sea estable */
    private static final Comparator<EventoConPrecios> POR_FECHA =
            Comparator.<EventoConPrecios, Instant>comparing(e -> e.evento().fecha())
                    .thenComparing(e -> e.evento().id());

    private final RepositorioCatalogo repositorio;

    /** ListarEventos recibe el repositorio del que lee los eventos */
    public ListarEventos(RepositorioCatalogo repositorio) {
        this.repositorio = Requerido.valor(repositorio, "repositorio");
    }

    /** ejecutar devuelve los eventos ordenados por fecha, o una lista vacía si el catálogo no tiene ninguno */
    public List<EventoConPrecios> ejecutar() {
        return repositorio.listarEventos().stream().sorted(POR_FECHA).toList();
    }
}
