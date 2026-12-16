package ticketera.inventario.adaptador.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.AHORA;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.ASIENTO;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.COMPRADOR;
import static ticketera.inventario.adaptador.grpc.InventarioConPostgres.EVENTO;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.plataforma.grpc.ServidorInterno;
import ticketera.plataforma.observabilidad.Correlacion;
import ticketera.plataforma.observabilidad.InterceptorDeCorrelacion;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;
import ticketera.plataforma.seguridad.ValidadorDeToken;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.LiberarReservaResponse;
import ticketera.v1.ObtenerReservaVigenteRequest;
import ticketera.v1.ObtenerReservaVigenteResponse;
import ticketera.v1.ReservarAsientoRequest;
import ticketera.v1.ReservarAsientoResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** FixturesDeInventarioTest reproduce cada ejemplo del contrato contra los dos puertos y PostgreSQL real */
@Testcontainers(disabledWithoutDocker = true)
class FixturesDeInventarioTest {

    /** POSTGRES es la base real de la prueba */
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    /** CARPETA es la de los ejemplos de Inventario, relativa al módulo */
    private static final Path CARPETA = Path.of("../../docs/contratos/fixtures/inventario");

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    private static InventarioConPostgres inventario;
    private static EmisorDePrueba emisor;
    private static Server publico;
    private static ServidorInterno interno;
    private static ManagedChannel canalPublico;
    private static ManagedChannel canalInterno;

    private final AtomicReference<Metadata> cabeceras = new AtomicReference<>();
    private final AtomicReference<Metadata> finales = new AtomicReference<>();

    /** arrancar migra la base y levanta los dos puertos con sus interceptores */
    @BeforeAll
    static void arrancar() throws IOException {
        inventario = new InventarioConPostgres(POSTGRES);
        emisor = new EmisorDePrueba(LLAVE);
        publico = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(ServerInterceptors.intercept(
                        new ServicioDeInventario(inventario.consultarDisponibilidad, inventario.reservarAsiento),
                        new InterceptorDeSeguridad(new ValidadorDeToken(emisor.propiedades())),
                        new InterceptorDeCorrelacion()))
                .build()
                .start();
        interno = new ServidorInterno(new InetSocketAddress("127.0.0.1", 0),
                ServerInterceptors.intercept(new ServicioDeInventarioInterno(inventario.gestionReservas),
                        new InterceptorDeCorrelacion()),
                Duration.ofSeconds(2));
        interno.start();
        canalPublico = canal(publico.getPort());
        canalInterno = canal(interno.puerto());
    }

    /** detener cierra los canales, los servidores, el emisor y la base */
    @AfterAll
    static void detener() {
        canalPublico.shutdownNow();
        canalInterno.shutdownNow();
        publico.shutdownNow();
        interno.stop();
        emisor.close();
        inventario.close();
    }

    /** reiniciar deja un asiento libre antes de cada ejemplo */
    @BeforeEach
    void reiniciar() {
        inventario.reiniciar();
    }

    /** noHayEjemplosSinPrueba falla cuando la carpeta suma o pierde un archivo */
    @Test
    void noHayEjemplosSinPrueba() throws IOException {
        try (Stream<Path> archivos = Files.list(CARPETA)) {
            assertThat(archivos.map(archivo -> archivo.getFileName().toString())).containsExactlyInAnyOrder(
                    "reservar_ok.json", "reservar_asiento_ocupado.json", "obtener_vigente.json",
                    "confirmar_ok.json", "confirmar_reserva_vencida.json", "liberar_repetido.json");
        }
    }

    /** elServicioReproduceElEjemplo prepara el estado del caso, hace la llamada y compara la respuesta o el error */
    @ParameterizedTest
    @ValueSource(strings = {"reservar_ok", "reservar_asiento_ocupado", "obtener_vigente", "confirmar_ok",
            "confirmar_reserva_vencida", "liberar_repetido"})
    void elServicioReproduceElEjemplo(String caso) throws IOException {
        JsonNode ejemplo = JsonMapper.builder().build().readTree(Files.readString(CARPETA.resolve(caso + ".json")));
        assertThat(ejemplo.get("caso").asString()).isEqualTo(caso);
        preparar(caso);
        String correlacion = ejemplo.get("cabeceras").get(Correlacion.CABECERA).asString();

        switch (ejemplo.get("metodo").asString()) {
            case "ticketera.v1.InventarioService/ReservarAsiento" -> comprobar(ejemplo,
                    ReservarAsientoRequest.newBuilder(), ReservarAsientoResponse.newBuilder(),
                    peticion -> InventarioServiceGrpc.newBlockingStub(comoComprador(correlacion))
                            .reservarAsiento((ReservarAsientoRequest) peticion));
            case "ticketera.v1.InventarioInternoService/ObtenerReservaVigente" -> comprobar(ejemplo,
                    ObtenerReservaVigenteRequest.newBuilder(), ObtenerReservaVigenteResponse.newBuilder(),
                    peticion -> InventarioInternoServiceGrpc.newBlockingStub(sinToken(correlacion))
                            .obtenerReservaVigente((ObtenerReservaVigenteRequest) peticion));
            case "ticketera.v1.InventarioInternoService/ConfirmarReserva" -> comprobar(ejemplo,
                    ConfirmarReservaRequest.newBuilder(), ConfirmarReservaResponse.newBuilder(),
                    peticion -> InventarioInternoServiceGrpc.newBlockingStub(sinToken(correlacion))
                            .confirmarReserva((ConfirmarReservaRequest) peticion));
            case "ticketera.v1.InventarioInternoService/LiberarReserva" -> comprobar(ejemplo,
                    LiberarReservaRequest.newBuilder(), LiberarReservaResponse.newBuilder(),
                    peticion -> InventarioInternoServiceGrpc.newBlockingStub(sinToken(correlacion))
                            .liberarReserva((LiberarReservaRequest) peticion));
            default -> throw new AssertionError("Método sin prueba: " + ejemplo.get("metodo").asString());
        }

        Metadata recibidas = cabeceras.get() != null ? cabeceras.get() : finales.get();
        assertThat(recibidas.get(Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER)))
                .isEqualTo(correlacion);
    }

    /** preparar deja la base en el estado que supone cada ejemplo */
    private static void preparar(String caso) {
        switch (caso) {
            case "reservar_asiento_ocupado" -> inventario.reservarAsiento.ejecutar(
                    new ReservarAsiento.Solicitud("otro-comprador", EVENTO, ASIENTO, "otra-solicitud"));
            case "obtener_vigente", "confirmar_ok" ->
                    inventario.reservaActiva(UUID.fromString("22222222-2222-4222-8222-222222222222"), AHORA);
            case "confirmar_reserva_vencida" -> inventario.reservaActiva(
                    UUID.fromString("20000000-0000-4000-8000-000000000005"), AHORA.minus(Duration.ofHours(1)));
            case "liberar_repetido" -> {
                UUID reservaId = UUID.fromString("20000000-0000-4000-8000-000000000002");
                inventario.reservaActiva(reservaId, AHORA);
                inventario.gestionReservas.liberar(reservaId);
            }
            default -> {
            }
        }
    }

    /** comprobar arma la petición del ejemplo, llama y compara; el reservaId que genera el servicio solo se valida en su forma */
    private static void comprobar(JsonNode ejemplo, Message.Builder peticion, Message.Builder esperada,
            Function<Message, Message> llamada) throws InvalidProtocolBufferException {
        JsonFormat.parser().merge(ejemplo.get("solicitud").toString(), peticion);
        JsonNode error = ejemplo.get("error");
        if (error != null) {
            StatusRuntimeException falla = catchThrowableOfType(StatusRuntimeException.class,
                    () -> llamada.apply(peticion.build()));
            assertThat(falla.getStatus().getCode().name()).isEqualTo(error.get("codigo").asString());
            assertThat(InventarioConPostgres.razonDe(falla)).isEqualTo(error.get("reason").asString());
            return;
        }
        Message respuesta = llamada.apply(peticion.build());
        JsonFormat.parser().merge(ejemplo.get("respuesta").toString(), esperada);
        if (respuesta instanceof ReservarAsientoResponse reservada) {
            UUID generada = UUID.fromString(reservada.getReservaId());
            ((ReservarAsientoResponse.Builder) esperada).setReservaId(generada.toString());
        }
        assertThat(respuesta).isEqualTo(esperada.build());
    }

    /** comoComprador devuelve el canal público con un token del comprador de ejemplo y el id de correlación */
    private Channel comoComprador(String correlacion) {
        Map<String, Object> reclamos = EmisorDePrueba.reclamos("comprador");
        reclamos.put("sub", COMPRADOR);
        Metadata salida = cabecerasCon(correlacion);
        salida.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, reclamos));
        return interceptado(canalPublico, salida);
    }

    /** sinToken devuelve el canal interno con solo el id de correlación */
    private Channel sinToken(String correlacion) {
        return interceptado(canalInterno, cabecerasCon(correlacion));
    }

    /** interceptado envía las cabeceras indicadas y captura las de la respuesta */
    private Channel interceptado(ManagedChannel canal, Metadata salida) {
        return ClientInterceptors.intercept(canal,
                MetadataUtils.newAttachHeadersInterceptor(salida),
                MetadataUtils.newCaptureMetadataInterceptor(cabeceras, finales));
    }

    /** cabecerasCon crea la metadata con el id de correlación del ejemplo */
    private static Metadata cabecerasCon(String correlacion) {
        Metadata salida = new Metadata();
        salida.put(Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER), correlacion);
        return salida;
    }

    /** canal abre un cliente sin cifrado hacia un puerto local */
    private static ManagedChannel canal(int puerto) {
        return Grpc.newChannelBuilderForAddress("127.0.0.1", puerto, InsecureChannelCredentials.create()).build();
    }
}
