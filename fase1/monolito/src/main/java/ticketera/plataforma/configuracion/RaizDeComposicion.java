package ticketera.plataforma.configuracion;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import ticketera.catalogo.adaptador.grpc.ServicioDeCatalogo;
import ticketera.catalogo.adaptador.persistencia.RepositorioCatalogoJdbc;
import ticketera.catalogo.aplicacion.ListarAsientosDeEvento;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.catalogo.aplicacion.RepositorioCatalogo;

/** RaizDeComposicion es el único lugar donde se ensamblan los módulos de la plataforma */
@Configuration(proxyBeanMethods = false)
public class RaizDeComposicion {

    /** repositorioCatalogo crea la persistencia de Catálogo sobre la conexión de la aplicación */
    @Bean
    RepositorioCatalogo repositorioCatalogo(JdbcClient jdbc) {
        return new RepositorioCatalogoJdbc(jdbc);
    }

    /** listarEventos crea el caso de uso que consulta la cartelera */
    @Bean
    ListarEventos listarEventos(RepositorioCatalogo repositorio) {
        return new ListarEventos(repositorio);
    }

    /** listarAsientosDeEvento crea el caso de uso que consulta los asientos de un evento */
    @Bean
    ListarAsientosDeEvento listarAsientosDeEvento(RepositorioCatalogo repositorio) {
        return new ListarAsientosDeEvento(repositorio);
    }

    /** servicioDeCatalogo crea el servicio gRPC de Catálogo, que el servidor publica por ser un bean */
    @Bean
    ServicioDeCatalogo servicioDeCatalogo(ListarEventos listarEventos) {
        return new ServicioDeCatalogo(listarEventos);
    }
}
