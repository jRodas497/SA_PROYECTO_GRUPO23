package ticketera.catalogo.adaptador.grpc;

import com.google.protobuf.Timestamp;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ticketera.catalogo.aplicacion.EventoConPrecios;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.catalogo.dominio.PrecioDeZona;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.Dinero;
import ticketera.v1.Evento;
import ticketera.v1.ListarEventosRequest;
import ticketera.v1.ListarEventosResponse;
import ticketera.v1.Zona;

/** ServicioDeCatalogo atiende las llamadas gRPC de Catálogo con sus casos de uso */
public class ServicioDeCatalogo extends CatalogoServiceGrpc.CatalogoServiceImplBase {

    /** LOG registra las fallas inesperadas con su causa */
    private static final Logger LOG = LoggerFactory.getLogger(ServicioDeCatalogo.class);

    private final ListarEventos listarEventos;

    /** ServicioDeCatalogo recibe el caso de uso que consulta los eventos */
    public ServicioDeCatalogo(ListarEventos listarEventos) {
        this.listarEventos = listarEventos;
    }

    /** listarEventos responde la cartelera, o el error interno si no se puede armar */
    @Override
    public void listarEventos(ListarEventosRequest peticion, StreamObserver<ListarEventosResponse> respuesta) {
        ListarEventosResponse cartelera;
        try {
            cartelera = ListarEventosResponse.newBuilder()
                    .addAllEventos(listarEventos.ejecutar().stream().map(ServicioDeCatalogo::evento).toList())
                    .build();
        } catch (RuntimeException inesperada) {
            LOG.error("Falló ListarEventos", inesperada);
            respuesta.onError(ErroresGrpc.errorInterno());
            return;
        }
        respuesta.onNext(cartelera);
        respuesta.onCompleted();
    }

    /** evento convierte un evento con sus precios en el mensaje del contrato */
    private static Evento evento(EventoConPrecios origen) {
        return Evento.newBuilder()
                .setEventoId(origen.evento().id())
                .setNombre(origen.evento().nombre())
                .setLugar(origen.evento().lugar().nombre())
                .setFecha(fecha(origen.evento().fecha()))
                .addAllZonas(origen.precios().stream().map(ServicioDeCatalogo::zona).toList())
                .build();
    }

    /** zona convierte el precio de una zona en el mensaje del contrato */
    private static Zona zona(PrecioDeZona origen) {
        return Zona.newBuilder()
                .setZonaId(origen.zona().id())
                .setNombre(origen.zona().nombre())
                .setPrecio(Dinero.newBuilder()
                        .setMoneda(origen.precio().moneda())
                        .setCentavos(origen.precio().centavos()))
                .build();
    }

    /** fecha convierte un instante en la marca de tiempo del contrato */
    private static Timestamp fecha(Instant instante) {
        return Timestamp.newBuilder()
                .setSeconds(instante.getEpochSecond())
                .setNanos(instante.getNano())
                .build();
    }
}
