package ticketera.catalogo.adaptador.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import ticketera.catalogo.aplicacion.EventoConPrecios;
import ticketera.catalogo.aplicacion.ListarEventos;
import ticketera.catalogo.aplicacion.RepositorioCatalogo;
import ticketera.catalogo.dominio.Asiento;
import ticketera.catalogo.dominio.Dinero;
import ticketera.catalogo.dominio.Evento;
import ticketera.catalogo.dominio.Lugar;
import ticketera.catalogo.dominio.PrecioDeZona;
import ticketera.catalogo.dominio.Zona;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;
import ticketera.plataforma.seguridad.ValidadorDeToken;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.ListarEventosRequest;
import ticketera.v1.ListarEventosResponse;

/** ServicioDeCatalogoTest comprueba el servicio en un servidor gRPC en proceso detrás del interceptor de seguridad */
class ServicioDeCatalogoTest {

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    private static EmisorDePrueba emisor;

    private final AtomicInteger consultas = new AtomicInteger();
    private final List<AutoCloseable> recursos = new ArrayList<>();

    /** arrancarEmisor levanta el JWKS local */
    @BeforeAll
    static void arrancarEmisor() {
        emisor = new EmisorDePrueba(LLAVE);
    }

    /** detenerEmisor apaga el JWKS local */
    @AfterAll
    static void detenerEmisor() {
        emisor.close();
    }

    /** detenerServidores cierra el canal y el servidor abiertos por la prueba */
    @AfterEach
    void detenerServidores() throws Exception {
        for (AutoCloseable recurso : recursos.reversed()) {
            recurso.close();
        }
    }

    /** conTokenDevuelveLosEventosConSusZonasYPrecios verifica la respuesta completa para cada rol */
    @ParameterizedTest
    @ValueSource(strings = {"comprador", "organizador-staff", "administrador"})
    void conTokenDevuelveLosEventosConSusZonasYPrecios(String rol) throws IOException {
        EventoConPrecios segundo = evento("evento-2", "2027-03-20T23:00:00Z");
        EventoConPrecios primero = evento("evento-1", "2027-02-14T02:00:00Z");

        ListarEventosResponse respuesta = listar(con(servir(() -> List.of(segundo, primero)), rol));

        assertEquals(2, respuesta.getEventosCount());
        ticketera.v1.Evento evento = respuesta.getEventos(0);
        assertEquals("evento-1", evento.getEventoId());
        assertEquals("Evento evento-1", evento.getNombre());
        assertEquals("Estadio de prueba", evento.getLugar());
        assertEquals(Instant.parse("2027-02-14T02:00:00Z").getEpochSecond(), evento.getFecha().getSeconds());
        assertEquals(0, evento.getFecha().getNanos());
        assertEquals(1, evento.getZonasCount());
        assertEquals("zona-1", evento.getZonas(0).getZonaId());
        assertEquals("Palco", evento.getZonas(0).getNombre());
        assertEquals("GTQ", evento.getZonas(0).getPrecio().getMoneda());
        assertEquals(80_000, evento.getZonas(0).getPrecio().getCentavos());
        assertEquals("evento-2", respuesta.getEventos(1).getEventoId());
    }

    /** unCatalogoVacioRespondeSinEventos verifica que no tener eventos no es un error */
    @Test
    void unCatalogoVacioRespondeSinEventos() throws IOException {
        ListarEventosResponse respuesta = listar(con(servir(List::of), "comprador"));

        assertEquals(0, respuesta.getEventosCount());
    }

    /** sinTokenNoSeAutenticaNiSeConsultaElCatalogo verifica que la llamada no llega al caso de uso */
    @Test
    void sinTokenNoSeAutenticaNiSeConsultaElCatalogo() throws IOException {
        var cliente = CatalogoServiceGrpc.newBlockingStub(servir(List::of));

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class, () -> listar(cliente));

        assertEquals(Status.Code.UNAUTHENTICATED, falla.getStatus().getCode());
        assertEquals("TOKEN_INVALIDO", informacionDe(falla).getReason());
        assertEquals(0, consultas.get());
    }

    /** unaFallaDelRepositorioRespondeErrorInternoSinTextoDeLaCausa verifica que la causa solo queda en el registro */
    @Test
    void unaFallaDelRepositorioRespondeErrorInternoSinTextoDeLaCausa() throws IOException {
        String host = "db.ejemplo.interno";
        String usuario = "usuario_de_ejemplo";
        String causa = "Connection to " + host + ":5432 refused for user \"" + usuario + "\"";
        var cliente = con(servir(() -> {
            throw new IllegalStateException(causa);
        }), "comprador");
        Logger registro = (Logger) LoggerFactory.getLogger(ServicioDeCatalogo.class);
        ListAppender<ILoggingEvent> capturado = new ListAppender<>();
        capturado.start();
        registro.addAppender(capturado);

        StatusRuntimeException falla;
        try {
            falla = assertThrows(StatusRuntimeException.class, () -> listar(cliente));
        } finally {
            registro.detachAppender(capturado);
        }

        assertEquals(Status.Code.INTERNAL, falla.getStatus().getCode());
        assertEquals("Ocurrió un error interno", falla.getStatus().getDescription());
        assertNull(falla.getStatus().getCause());
        com.google.rpc.Status detalle = StatusProto.fromThrowable(falla);
        assertEquals(1, detalle.getDetailsCount());
        ErrorInfo informacion = informacionDe(falla);
        assertEquals("ticketera.v1", informacion.getDomain());
        assertEquals("ERROR_INTERNO", informacion.getReason());
        assertTrue(informacion.getMetadataMap().isEmpty());
        String recibido = detalle.toByteString().toStringUtf8() + falla.getMessage() + falla.getTrailers();
        for (String secreto : List.of(host, usuario, "Connection", "5432", "IllegalStateException")) {
            assertFalse(recibido.contains(secreto), secreto);
        }
        assertEquals(1, capturado.list.size());
        assertEquals(causa, capturado.list.getFirst().getThrowableProxy().getMessage());
    }

    /** servir levanta el servicio sobre los eventos indicados, con el interceptor de seguridad, y devuelve su canal */
    private ManagedChannel servir(Supplier<List<EventoConPrecios>> eventos) throws IOException {
        RepositorioCatalogo repositorio = new RepositorioCatalogo() {
            /** listarEventos cuenta la consulta y devuelve los eventos de la prueba */
            @Override
            public List<EventoConPrecios> listarEventos() {
                consultas.incrementAndGet();
                return eventos.get();
            }

            /** listarAsientosDeEvento devuelve una lista vacía porque el servicio no la usa */
            @Override
            public List<Asiento> listarAsientosDeEvento(String eventoId) {
                return List.of();
            }
        };
        InterceptorDeSeguridad interceptor = new InterceptorDeSeguridad(new ValidadorDeToken(emisor.propiedades()));
        String nombre = InProcessServerBuilder.generateName();
        Server servidor = InProcessServerBuilder.forName(nombre)
                .directExecutor()
                .addService(ServerInterceptors.intercept(
                        new ServicioDeCatalogo(new ListarEventos(repositorio)), interceptor))
                .build()
                .start();
        ManagedChannel canal = InProcessChannelBuilder.forName(nombre).directExecutor().build();
        recursos.add(servidor::shutdownNow);
        recursos.add(canal::shutdownNow);
        return canal;
    }

    /** con crea un cliente que envía un token válido del rol indicado */
    private static CatalogoServiceGrpc.CatalogoServiceBlockingStub con(ManagedChannel canal, String rol) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos(rol)));
        return CatalogoServiceGrpc.newBlockingStub(canal)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    /** listar llama a ListarEventos con el cliente indicado */
    private static ListarEventosResponse listar(CatalogoServiceGrpc.CatalogoServiceBlockingStub cliente) {
        return cliente.listarEventos(ListarEventosRequest.getDefaultInstance());
    }

    /** informacionDe extrae el ErrorInfo de una respuesta de error */
    private static ErrorInfo informacionDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetails(0).unpack(ErrorInfo.class);
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
    }

    /** evento crea un evento de prueba con una zona */
    private static EventoConPrecios evento(String id, String fecha) {
        Evento evento = new Evento(id, "Evento " + id, new Lugar("lugar-1", "Estadio de prueba"), Instant.parse(fecha));
        Zona zona = new Zona("zona-1", "lugar-1", "Palco");
        return new EventoConPrecios(evento, List.of(new PrecioDeZona(id, zona, new Dinero("GTQ", 80_000))));
    }
}
