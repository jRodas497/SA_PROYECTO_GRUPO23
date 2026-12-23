package ticketera.notificaciones.adaptador.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ticketera.notificaciones.adaptador.persistencia.BoletosJdbc;
import ticketera.notificaciones.adaptador.persistencia.OutboxJdbc;
import ticketera.notificaciones.adaptador.persistencia.TransaccionesJdbc;
import ticketera.notificaciones.adaptador.qr.GeneradorQrZxing;
import ticketera.notificaciones.aplicacion.EmitirBoleto;
import ticketera.notificaciones.aplicacion.EmitirBoleto.CompraConfirmada;
import ticketera.notificaciones.aplicacion.ValidarBoleto;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.plataforma.configuracion.MigracionesPorModulo;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;
import ticketera.plataforma.seguridad.ValidadorDeToken;
import ticketera.v1.BoletosServiceGrpc;
import ticketera.v1.BoletosServiceGrpc.BoletosServiceBlockingStub;
import ticketera.v1.ResultadoValidacion;
import ticketera.v1.ValidarBoletoRequest;
import ticketera.v1.ValidarBoletoResponse;

/**
 * ServicioDeBoletosTest valida boletos emitidos de verdad, por gRPC en proceso, detrás del interceptor de seguridad y
 * contra un PostgreSQL real, que es quien garantiza un solo uso
 */
@Testcontainers(disabledWithoutDocker = true)
class ServicioDeBoletosTest {

    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");
    private static final String EVENTO = "evento-1";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7-alpine");

    private static EmisorDePrueba emisor;
    private static JdbcClient jdbc;
    private static EmitirBoleto emitir;

    private final SimpleMeterRegistry registro = new SimpleMeterRegistry();
    private Server servidor;
    private ManagedChannel canal;

    @BeforeAll
    static void preparar() {
        emisor = new EmisorDePrueba(LLAVE);
        var base = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = JdbcClient.create(base);
        jdbc.sql("CREATE SCHEMA notificaciones").update();
        new MigracionesPorModulo(List.of("notificaciones")).migrar(base);
        emitir = new EmitirBoleto(new BoletosJdbc(jdbc), new OutboxJdbc(jdbc, () -> "prueba"),
                new GeneradorQrZxing(), new TransaccionesJdbc(new DataSourceTransactionManager(base)), Clock.systemUTC());
    }

    @AfterAll
    static void cerrar() {
        emisor.close();
    }

    @BeforeEach
    void servir() throws Exception {
        String nombre = InProcessServerBuilder.generateName();
        servidor = InProcessServerBuilder.forName(nombre)
                .addService(ServerInterceptors.intercept(
                        new ServicioDeBoletos(new ValidarBoleto(new BoletosJdbc(jdbc), Clock.systemUTC()), registro),
                        new InterceptorDeSeguridad(new ValidadorDeToken(emisor.propiedades()))))
                .build().start();
        canal = InProcessChannelBuilder.forName(nombre).build();
    }

    @AfterEach
    void detener() {
        canal.shutdownNow();
        servidor.shutdownNow();
    }

    /** elBoletoEntraUnaVezYElSegundoEscaneoSeRechaza es el requisito de la entrada, con la hora del primer uso */
    @Test
    void elBoletoEntraUnaVezYElSegundoEscaneoSeRechaza() {
        Boleto boleto = emitir("A-1");

        ValidarBoletoResponse primero = staff().validarBoleto(escaneo(boleto, EVENTO, UUID.randomUUID()));
        ValidarBoletoResponse segundo = staff().validarBoleto(escaneo(boleto, EVENTO, UUID.randomUUID()));

        assertEquals(ResultadoValidacion.RESULTADO_VALIDACION_ACEPTADO, primero.getResultado());
        assertEquals("A-1", primero.getAsientoId());
        assertEquals(boleto.boletoId().toString(), primero.getBoletoId());
        assertEquals(ResultadoValidacion.RESULTADO_VALIDACION_YA_USADO, segundo.getResultado());
        assertEquals(primero.getUsadoEn(), segundo.getUsadoEn());
        assertEquals(1, contados("aceptado"));
        assertEquals(1, contados("ya_usado"));
    }

    /** reintentarLaMismaLecturaEsIdempotente verifica que una respuesta perdida en la red no deja a nadie afuera */
    @Test
    void reintentarLaMismaLecturaEsIdempotente() {
        Boleto boleto = emitir("A-2");
        ValidarBoletoRequest lectura = escaneo(boleto, EVENTO, UUID.randomUUID());

        ValidarBoletoResponse primero = staff().validarBoleto(lectura);
        ValidarBoletoResponse reintento = staff().validarBoleto(lectura);

        assertEquals(primero, reintento);
        assertEquals(1, contados("aceptado"), "el reintento no cuenta como otra persona que entró");
        assertEquals(1, contados("repetido"));
    }

    /** treintaEscaneosALaVezDejanEntrarAUnaSolaPersona prueba la carrera entre puertas contra PostgreSQL */
    @Test
    void treintaEscaneosALaVezDejanEntrarAUnaSolaPersona() throws Exception {
        Boleto boleto = emitir("A-3");
        var salida = new CountDownLatch(1);
        List<Future<ResultadoValidacion>> escaneos = new ArrayList<>();
        try (var hilos = Executors.newFixedThreadPool(30)) {
            for (int i = 0; i < 30; i++) {
                escaneos.add(hilos.submit(() -> {
                    salida.await();
                    return staff().validarBoleto(escaneo(boleto, EVENTO, UUID.randomUUID())).getResultado();
                }));
            }
            salida.countDown();
            int aceptados = 0;
            for (Future<ResultadoValidacion> escaneo : escaneos) {
                ResultadoValidacion resultado = escaneo.get();
                aceptados += resultado == ResultadoValidacion.RESULTADO_VALIDACION_ACEPTADO ? 1 : 0;
                assertTrue(resultado == ResultadoValidacion.RESULTADO_VALIDACION_ACEPTADO
                        || resultado == ResultadoValidacion.RESULTADO_VALIDACION_YA_USADO);
            }
            assertEquals(1, aceptados);
        }
    }

    /** losCodigosInvalidosNoEntranNiGastanElBoleto cubre otro evento, un secreto alterado y un QR cualquiera */
    @Test
    void losCodigosInvalidosNoEntranNiGastanElBoleto() {
        Boleto boleto = emitir("A-4");
        String alterado = Boleto.codigoPara(boleto.boletoId(), "AAAAAAAAAAAAAAAAAAAAAA");

        assertEquals(ResultadoValidacion.RESULTADO_VALIDACION_OTRO_EVENTO,
                staff().validarBoleto(escaneo(boleto, "evento-2", UUID.randomUUID())).getResultado());
        ValidarBoletoResponse falso = staff().validarBoleto(peticion(alterado));
        assertEquals(ResultadoValidacion.RESULTADO_VALIDACION_NO_RECONOCIDO, falso.getResultado());
        assertEquals("", falso.getBoletoId(), "un código falso no revela que el boleto existe");
        assertEquals(ResultadoValidacion.RESULTADO_VALIDACION_NO_RECONOCIDO,
                staff().validarBoleto(peticion("https://ejemplo.com/menu")).getResultado());

        assertEquals(ResultadoValidacion.RESULTADO_VALIDACION_ACEPTADO,
                staff().validarBoleto(escaneo(boleto, EVENTO, UUID.randomUUID())).getResultado());
    }

    /** soloElPersonalDelEventoPuedeValidar verifica 401 y 403, y que el intento no gasta el boleto */
    @Test
    void soloElPersonalDelEventoPuedeValidar() {
        Boleto boleto = emitir("A-5");
        ValidarBoletoRequest lectura = escaneo(boleto, EVENTO, UUID.randomUUID());

        assertEquals(Status.Code.UNAUTHENTICATED, falla(BoletosServiceGrpc.newBlockingStub(canal), lectura));
        assertEquals(Status.Code.PERMISSION_DENIED, falla(con("comprador"), lectura));
        assertEquals(Status.Code.PERMISSION_DENIED, falla(con("administrador"), lectura));

        assertEquals(ResultadoValidacion.RESULTADO_VALIDACION_ACEPTADO, staff().validarBoleto(lectura).getResultado());
    }

    /** faltarUnDatoRespondeInvalidArgument verifica los argumentos y su razón estable */
    @Test
    void faltarUnDatoRespondeInvalidArgument() throws Exception {
        for (ValidarBoletoRequest mala : List.of(
                ValidarBoletoRequest.newBuilder().setEventoId(EVENTO).setEscaneoId(UUID.randomUUID().toString()).build(),
                peticion("TKT1.x").toBuilder().clearEventoId().build(),
                peticion("TKT1.x").toBuilder().clearEscaneoId().build(),
                peticion("TKT1.x").toBuilder().setEscaneoId("no-es-uuid").build())) {
            var error = assertThrows(StatusRuntimeException.class, () -> staff().validarBoleto(mala));
            assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
            assertEquals("ARGUMENTO_INVALIDO",
                    StatusProto.fromThrowable(error).getDetails(0).unpack(ErrorInfo.class).getReason());
        }
    }

    /** laVersionAnteriorSigueInsertandoYElUsoNoQuedaAMedias verifica lo que promete la migración V2 */
    @Test
    void laVersionAnteriorSigueInsertandoYElUsoNoQuedaAMedias() {
        Boleto boleto = emitir("A-6");

        assertThrows(RuntimeException.class, () -> jdbc.sql(
                "UPDATE notificaciones.boletos SET usado_en = now() WHERE boleto_id = ?").param(boleto.boletoId()).update());
        assertFalse(jdbc.sql("SELECT usado_en IS NOT NULL FROM notificaciones.boletos WHERE boleto_id = ?")
                .param(boleto.boletoId()).query(Boolean.class).single());
    }

    private static Status.Code falla(BoletosServiceBlockingStub cliente, ValidarBoletoRequest lectura) {
        return assertThrows(StatusRuntimeException.class, () -> cliente.validarBoleto(lectura)).getStatus().getCode();
    }

    private double contados(String resultado) {
        return registro.counter(ServicioDeBoletos.METRICA, "resultado", resultado).count();
    }

    private BoletosServiceBlockingStub staff() {
        return con("organizador-staff");
    }

    private BoletosServiceBlockingStub con(String rol) {
        Map<String, Object> reclamos = EmisorDePrueba.reclamos(rol);
        var cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, reclamos));
        return BoletosServiceGrpc.newBlockingStub(canal)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    private static Boleto emitir(String asiento) {
        return emitir.ejecutar(new CompraConfirmada(UUID.randomUUID(), UUID.randomUUID(), EVENTO, asiento,
                "comprador-1")).boleto();
    }

    private static ValidarBoletoRequest escaneo(Boleto boleto, String evento, UUID escaneoId) {
        return ValidarBoletoRequest.newBuilder().setCodigoQr(boleto.codigoQr()).setEventoId(evento)
                .setEscaneoId(escaneoId.toString()).build();
    }

    private static ValidarBoletoRequest peticion(String codigo) {
        return ValidarBoletoRequest.newBuilder().setCodigoQr(codigo).setEventoId(EVENTO)
                .setEscaneoId(UUID.randomUUID().toString()).build();
    }
}
