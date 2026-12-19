package ticketera.plataforma.seguridad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ticketera.v1.CatalogoServiceGrpc;
import ticketera.v1.CrearOrdenRequest;
import ticketera.v1.CrearOrdenResponse;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ListarEventosRequest;
import ticketera.v1.ListarEventosResponse;
import ticketera.v1.OrdenesServiceGrpc;
import ticketera.v1.ReservarAsientoRequest;
import ticketera.v1.ReservarAsientoResponse;

/** InterceptorDeSeguridadTest comprueba el interceptor en un servidor gRPC en proceso con las clases base generadas */
class InterceptorDeSeguridadTest {

    /** TEXTO serializa los mensajes del método de prueba que no figura en la matriz */
    private static final MethodDescriptor.Marshaller<String> TEXTO = new MethodDescriptor.Marshaller<>() {
        /** stream convierte el texto en bytes */
        @Override
        public InputStream stream(String valor) {
            return new ByteArrayInputStream(valor.getBytes(StandardCharsets.UTF_8));
        }

        /** parse convierte los bytes en texto */
        @Override
        public String parse(InputStream origen) {
            try {
                return new String(origen.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException falla) {
                throw new IllegalStateException(falla);
            }
        }
    };

    /** FUERA_DE_MATRIZ es un método servido que la matriz no menciona */
    private static final MethodDescriptor<String, String> FUERA_DE_MATRIZ = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("prueba.Servicio/Metodo")
            .setRequestMarshaller(TEXTO)
            .setResponseMarshaller(TEXTO)
            .build();

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    private static EmisorDePrueba emisor;

    private final List<Optional<PrincipalAutenticado>> atendidas = new CopyOnWriteArrayList<>();
    private final List<AutoCloseable> recursos = new ArrayList<>();
    private ManagedChannel canal;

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

    /** arrancarServidor monta los tres servicios, la salud y el método de prueba detrás del interceptor real */
    @BeforeEach
    void arrancarServidor() throws IOException {
        canal = servir(new ValidadorDeToken(emisor.propiedades()));
    }

    /** detenerServidores cierra los canales y servidores abiertos por la prueba */
    @AfterEach
    void detenerServidores() throws Exception {
        for (AutoCloseable recurso : recursos.reversed()) {
            recurso.close();
        }
    }

    /** sinCabeceraNoSeAutentica verifica el error estándar y que el servicio no se ejecuta */
    @Test
    void sinCabeceraNoSeAutentica() {
        assertNoAutenticado(() -> listarEventos(canal));
        assertTrue(atendidas.isEmpty());
    }

    /** unEsquemaDistintoDeBearerNoSeAutentica verifica las cabeceras que no traen un token con el esquema correcto */
    @ParameterizedTest
    @ValueSource(strings = {"Basic dXN1YXJpbw==", "Token abc", "Bearer", "Bearer ", "Bearer    ", "BearerX abc"})
    void unEsquemaDistintoDeBearerNoSeAutentica(String cabecera) {
        assertNoAutenticado(() -> listarEventos(con(cabecera)));
        assertTrue(atendidas.isEmpty());
    }

    /** unTokenSinEsquemaNoSeAutentica verifica que un token válido enviado sin Bearer no sirve */
    @Test
    void unTokenSinEsquemaNoSeAutentica() {
        assertNoAutenticado(() -> listarEventos(con(token("comprador"))));
    }

    /** unTokenInvalidoNoSeAutentica verifica que la firma de otra llave produce el mismo error estándar */
    @Test
    void unTokenInvalidoNoSeAutentica() {
        String ajeno = EmisorDePrueba.firmar(EmisorDePrueba.llave("vigente"), EmisorDePrueba.reclamos("comprador"));

        assertNoAutenticado(() -> listarEventos(con("Bearer " + ajeno)));
        assertTrue(atendidas.isEmpty());
    }

    /** elEsquemaSeAceptaSinDistinguirMayusculas verifica las variantes de escritura de Bearer */
    @ParameterizedTest
    @ValueSource(strings = {"Bearer ", "bearer ", "BEARER "})
    void elEsquemaSeAceptaSinDistinguirMayusculas(String esquema) {
        listarEventos(con(esquema + token("comprador")));

        assertEquals(1, atendidas.size());
    }

    /** elCompradorListaEventosYElServicioVeElPrincipal verifica que el servicio recibe el sub y los roles del token */
    @Test
    void elCompradorListaEventosYElServicioVeElPrincipal() {
        listarEventos(como("comprador"));

        PrincipalAutenticado principal = atendidas.getFirst().orElseThrow();
        assertEquals("usuario-de-prueba", principal.sub());
        assertEquals(java.util.Set.of("comprador"), principal.roles());
        assertTrue(ContextoDeSeguridad.principalActual().isEmpty());
    }

    /** elCompradorCreaOrdenes verifica que el rol de compra llega al servicio de órdenes */
    @Test
    void elCompradorCreaOrdenes() {
        OrdenesServiceGrpc.newBlockingStub(como("comprador")).crearOrden(CrearOrdenRequest.getDefaultInstance());

        assertEquals(1, atendidas.size());
    }

    /** elOrganizadorStaffNoReserva verifica el error de permisos y que el servicio no se ejecuta */
    @Test
    void elOrganizadorStaffNoReserva() {
        assertDenegado(() -> reservarAsiento(como("organizador-staff")));
        assertTrue(atendidas.isEmpty());
    }

    /** unTokenSinRolesNoTienePermiso verifica que autenticarse no basta */
    @Test
    void unTokenSinRolesNoTienePermiso() {
        assertDenegado(() -> listarEventos(como()));
        assertTrue(atendidas.isEmpty());
    }

    /** unMetodoFueraDeLaMatrizSeRechazaConToken verifica que ni el administrador ejecuta un método sin entrada */
    @Test
    void unMetodoFueraDeLaMatrizSeRechazaConToken() {
        assertDenegado(() -> llamarFueraDeMatriz(como("comprador", "organizador-staff", "administrador")));
        assertTrue(atendidas.isEmpty());
    }

    /** unMetodoFueraDeLaMatrizSinTokenNoRevelaQueExiste verifica que la autenticación se decide antes que la autorización */
    @Test
    void unMetodoFueraDeLaMatrizSinTokenNoRevelaQueExiste() {
        assertNoAutenticado(() -> llamarFueraDeMatriz(canal));
        assertTrue(atendidas.isEmpty());
    }

    /** laSaludRespondeSinTokenYConUnoInvalido verifica que el método público no mira la cabecera */
    @Test
    void laSaludRespondeSinTokenYConUnoInvalido() {
        for (Channel canalDeSalud : List.of(canal, con("Bearer basura"))) {
            HealthCheckResponse respuesta = HealthGrpc.newBlockingStub(canalDeSalud)
                    .check(HealthCheckRequest.getDefaultInstance());

            assertEquals(HealthCheckResponse.ServingStatus.SERVING, respuesta.getStatus());
        }
    }

    /** unaFallaInesperadaDelValidadorNoSeFiltra verifica que el cliente recibe el error estándar sin detalles de la causa */
    @Test
    void unaFallaInesperadaDelValidadorNoSeFiltra() throws IOException {
        ManagedChannel roto = servir(new ValidadorDeToken(emisor.propiedades()) {
            /** validar simula un defecto interno del validador */
            @Override
            public PrincipalAutenticado validar(String token) {
                throw new IllegalStateException("detalle interno");
            }
        });

        StatusRuntimeException falla = assertNoAutenticado(() -> listarEventos(roto));

        assertFalse(falla.getStatus().getDescription().contains("detalle interno"));
        assertFalse(StatusProto.fromThrowable(falla).toString().contains("detalle interno"));
        assertTrue(atendidas.isEmpty());
    }

    /** unTokenRechazadoDejaUnSoloAvisoConMetodoYCategoria verifica el registro de la falla de autenticación sin el token */
    @Test
    void unTokenRechazadoDejaUnSoloAvisoConMetodoYCategoria() {
        java.util.Map<String, Object> reclamos = EmisorDePrueba.reclamos("comprador");
        reclamos.put("aud", "otro-servicio");
        String token = EmisorDePrueba.firmar(LLAVE, reclamos);

        try (RegistroCapturado registro = new RegistroCapturado()) {
            assertNoAutenticado(() -> listarEventos(con("Bearer " + token)));

            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            String mensaje = avisos.getFirst().getFormattedMessage();
            assertTrue(mensaje.contains("ticketera.v1.CatalogoService/ListarEventos"), mensaje);
            assertTrue(mensaje.contains("AUDIENCIA"), mensaje);
            assertTrue(registro.eventos(Level.ERROR).isEmpty());
            assertFalse(registro.contiene(token));
        }
    }

    /** unPermisoDenegadoRegistraMetodoSubYRoles verifica el registro que permite diagnosticar un rol quitado */
    @Test
    void unPermisoDenegadoRegistraMetodoSubYRoles() {
        String token = token("organizador-staff");

        try (RegistroCapturado registro = new RegistroCapturado()) {
            assertDenegado(() -> reservarAsiento(con("Bearer " + token)));

            List<ILoggingEvent> avisos = registro.eventos(Level.WARN);
            assertEquals(1, avisos.size());
            String mensaje = avisos.getFirst().getFormattedMessage();
            assertTrue(mensaje.contains("ticketera.v1.InventarioService/ReservarAsiento"), mensaje);
            assertTrue(mensaje.contains("sub=usuario-de-prueba"), mensaje);
            assertTrue(mensaje.contains("organizador-staff"), mensaje);
            assertFalse(registro.contiene(token));
        }
    }

    /** servir levanta un servidor en proceso con el interceptor sobre el validador recibido y devuelve su canal */
    private ManagedChannel servir(ValidadorDeToken validador) throws IOException {
        InterceptorDeSeguridad interceptor = new InterceptorDeSeguridad(validador);
        String nombre = InProcessServerBuilder.generateName();
        InProcessServerBuilder constructor = InProcessServerBuilder.forName(nombre).directExecutor();
        for (ServerServiceDefinition servicio : servicios()) {
            constructor.addService(ServerInterceptors.intercept(servicio, interceptor));
        }
        Server servidor = constructor.build().start();
        ManagedChannel nuevo = InProcessChannelBuilder.forName(nombre).directExecutor().build();
        recursos.add(servidor::shutdownNow);
        recursos.add(nuevo::shutdownNow);
        return nuevo;
    }

    /** servicios crea los servicios de prueba, que anotan el principal de cada llamada que les llega */
    private List<ServerServiceDefinition> servicios() {
        CatalogoServiceGrpc.CatalogoServiceImplBase catalogo = new CatalogoServiceGrpc.CatalogoServiceImplBase() {
            /** listarEventos anota la llamada y responde vacío */
            @Override
            public void listarEventos(ListarEventosRequest peticion, StreamObserver<ListarEventosResponse> respuesta) {
                atender(respuesta, ListarEventosResponse.getDefaultInstance());
            }
        };
        InventarioServiceGrpc.InventarioServiceImplBase inventario = new InventarioServiceGrpc.InventarioServiceImplBase() {
            /** reservarAsiento anota la llamada y responde vacío */
            @Override
            public void reservarAsiento(ReservarAsientoRequest peticion, StreamObserver<ReservarAsientoResponse> respuesta) {
                atender(respuesta, ReservarAsientoResponse.getDefaultInstance());
            }
        };
        OrdenesServiceGrpc.OrdenesServiceImplBase ordenes = new OrdenesServiceGrpc.OrdenesServiceImplBase() {
            /** crearOrden anota la llamada y responde vacío */
            @Override
            public void crearOrden(CrearOrdenRequest peticion, StreamObserver<CrearOrdenResponse> respuesta) {
                atender(respuesta, CrearOrdenResponse.getDefaultInstance());
            }
        };
        ServerServiceDefinition prueba = ServerServiceDefinition.builder("prueba.Servicio")
                .addMethod(FUERA_DE_MATRIZ, ServerCalls.asyncUnaryCall((peticion, respuesta) -> atender(respuesta, "ok")))
                .build();
        return List.of(catalogo.bindService(), inventario.bindService(), ordenes.bindService(), prueba,
                new HealthStatusManager().getHealthService().bindService());
    }

    /** atender anota el principal visible para el servicio y completa la respuesta */
    private <T> void atender(StreamObserver<T> respuesta, T valor) {
        atendidas.add(ContextoDeSeguridad.principalActual());
        respuesta.onNext(valor);
        respuesta.onCompleted();
    }

    /** con devuelve el canal principal añadiendo la cabecera authorization indicada */
    private Channel con(String cabecera) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), cabecera);
        return ClientInterceptors.intercept(canal, MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    /** como devuelve el canal principal con un token válido de los roles indicados */
    private Channel como(String... roles) {
        return con("Bearer " + token(roles));
    }

    /** token firma un token válido con los roles indicados */
    private static String token(String... roles) {
        return EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos(roles));
    }

    /** listarEventos llama a ListarEventos por el canal indicado */
    private static void listarEventos(Channel destino) {
        CatalogoServiceGrpc.newBlockingStub(destino).listarEventos(ListarEventosRequest.getDefaultInstance());
    }

    /** reservarAsiento llama a ReservarAsiento por el canal indicado */
    private static void reservarAsiento(Channel destino) {
        InventarioServiceGrpc.newBlockingStub(destino).reservarAsiento(ReservarAsientoRequest.getDefaultInstance());
    }

    /** llamarFueraDeMatriz llama al método de prueba por el canal indicado */
    private static void llamarFueraDeMatriz(Channel destino) {
        ClientCalls.blockingUnaryCall(destino, FUERA_DE_MATRIZ, CallOptions.DEFAULT, "");
    }

    /** assertNoAutenticado verifica el código y el ErrorInfo de un token ausente o inválido */
    private static StatusRuntimeException assertNoAutenticado(Runnable llamada) {
        return assertError(llamada, Status.Code.UNAUTHENTICATED, "TOKEN_INVALIDO");
    }

    /** assertDenegado verifica el código y el ErrorInfo de un rol sin permiso */
    private static StatusRuntimeException assertDenegado(Runnable llamada) {
        return assertError(llamada, Status.Code.PERMISSION_DENIED, "PERMISO_DENEGADO");
    }

    /** assertError ejecuta una llamada que debe fallar y comprueba su código, su domain y su reason */
    private static StatusRuntimeException assertError(Runnable llamada, Status.Code codigo, String razon) {
        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class, llamada::run);
        assertEquals(codigo, falla.getStatus().getCode());
        com.google.rpc.Status detalle = StatusProto.fromThrowable(falla);
        assertEquals(codigo.value(), detalle.getCode());
        assertEquals(1, detalle.getDetailsCount());
        try {
            ErrorInfo informacion = detalle.getDetails(0).unpack(ErrorInfo.class);
            assertEquals("ticketera.v1", informacion.getDomain());
            assertEquals(razon, informacion.getReason());
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
        return falla;
    }
}
