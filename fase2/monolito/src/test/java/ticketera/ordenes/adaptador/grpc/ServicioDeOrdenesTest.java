package ticketera.ordenes.adaptador.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import ticketera.ordenes.adaptador.inventario.InventarioSinRespuesta;
import ticketera.ordenes.aplicacion.ConsultarOrden;
import ticketera.ordenes.aplicacion.CrearOrden;
import ticketera.ordenes.aplicacion.puertos.BoletosDeNotificaciones;
import ticketera.ordenes.aplicacion.puertos.RepositorioOrdenes;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario;
import ticketera.ordenes.aplicacion.puertos.ReservasDeInventario.ReservaVigente;
import ticketera.ordenes.aplicacion.puertos.Transacciones;
import ticketera.ordenes.dominio.Dinero;
import ticketera.ordenes.dominio.ErrorOrdenes;
import ticketera.ordenes.dominio.ErrorOrdenes.Motivo;
import ticketera.ordenes.dominio.Orden;
import ticketera.ordenes.dominio.OrdenCreada;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;
import ticketera.plataforma.seguridad.ValidadorDeToken;
import ticketera.v1.ConsultarOrdenRequest;
import ticketera.v1.CrearOrdenRequest;
import ticketera.v1.EstadoOrden;
import ticketera.v1.OrdenesServiceGrpc;

/** ServicioDeOrdenesTest comprueba el servicio en un servidor gRPC en proceso detrás del interceptor de seguridad */
class ServicioDeOrdenesTest {

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    /** AHORA es el instante fijo del reloj de los casos de uso */
    private static final Instant AHORA = Instant.parse("2026-12-11T15:00:00Z");

    /** COMPRADOR es el sub de los tokens de EmisorDePrueba */
    private static final String COMPRADOR = "usuario-de-prueba";

    private static EmisorDePrueba emisor;

    private final Map<UUID, ReservaVigente> vigentes = new HashMap<>();
    private final Map<UUID, Orden> ordenes = new HashMap<>();
    private final Map<UUID, String> codigos = new HashMap<>();
    private final List<OrdenCreada> publicados = new ArrayList<>();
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

    /** crearOrdenDevuelveLaOrdenPendienteConElTotalDeCatalogo verifica la respuesta y la solicitud de pago */
    @Test
    void crearOrdenDevuelveLaOrdenPendienteConElTotalDeCatalogo() throws IOException {
        UUID reservaId = reservaVigente();

        ticketera.v1.Orden orden = con(servir(), "comprador", COMPRADOR).crearOrden(crear(reservaId)).getOrden();

        assertEquals(reservaId.toString(), orden.getReservaId());
        assertEquals("evento-1", orden.getEventoId());
        assertEquals("A-1", orden.getAsientoId());
        assertEquals(EstadoOrden.ESTADO_ORDEN_PENDIENTE_PAGO, orden.getEstado());
        assertEquals("GTQ", orden.getTotal().getMoneda());
        assertEquals(45_000, orden.getTotal().getCentavos());
        assertEquals("", orden.getBoletoId());
        assertEquals(1, publicados.size());
        assertEquals(orden.getOrdenId(), publicados.getFirst().ordenId().toString());
        assertEquals(COMPRADOR, publicados.getFirst().compradorId());
    }

    /** repetirCrearOrdenDevuelveLaMismaOrden verifica la idempotencia del reintento */
    @Test
    void repetirCrearOrdenDevuelveLaMismaOrden() throws IOException {
        UUID reservaId = reservaVigente();
        var cliente = con(servir(), "comprador", COMPRADOR);

        String primera = cliente.crearOrden(crear(reservaId)).getOrden().getOrdenId();
        String reintento = cliente.crearOrden(crear(reservaId)).getOrden().getOrdenId();

        assertEquals(primera, reintento);
        assertEquals(1, publicados.size());
    }

    /** unaReservaVencidaRespondeFailedPrecondition verifica el error de CrearOrden fuera de tiempo */
    @Test
    void unaReservaVencidaRespondeFailedPrecondition() throws IOException {
        UUID vencida = UUID.randomUUID();

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(), "comprador", COMPRADOR).crearOrden(crear(vencida)));

        assertEquals(Status.Code.FAILED_PRECONDITION, falla.getStatus().getCode());
        assertEquals("RESERVA_NO_VIGENTE", informacionDe(falla).getReason());
        assertEquals("ticketera.v1", informacionDe(falla).getDomain());
    }

    /** consultarOrdenDevuelveLaOrdenDeSuComprador verifica la consulta del dueño */
    @Test
    void consultarOrdenDevuelveLaOrdenDeSuComprador() throws IOException {
        UUID reservaId = reservaVigente();
        ManagedChannel canal = servir();
        String ordenId = con(canal, "comprador", COMPRADOR).crearOrden(crear(reservaId)).getOrden().getOrdenId();

        ticketera.v1.Orden orden = con(canal, "comprador", COMPRADOR).consultarOrden(consultar(ordenId)).getOrden();

        assertEquals(ordenId, orden.getOrdenId());
        assertEquals(EstadoOrden.ESTADO_ORDEN_PENDIENTE_PAGO, orden.getEstado());
    }

    /** unaOrdenCompletadaTraeBoletoYCodigoQr verifica lo que la prueba de flujo espera de una compra terminada */
    @Test
    void unaOrdenCompletadaTraeBoletoYCodigoQr() throws IOException {
        UUID reservaId = reservaVigente();
        ManagedChannel canal = servir();
        String ordenId = con(canal, "comprador", COMPRADOR).crearOrden(crear(reservaId)).getOrden().getOrdenId();
        UUID id = UUID.fromString(ordenId);
        ordenes.put(id, ordenes.get(id).pasarA(ticketera.ordenes.dominio.EstadoOrden.PAGO_APROBADO)
                .pasarA(ticketera.ordenes.dominio.EstadoOrden.CONFIRMANDO_ASIENTO)
                .pasarA(ticketera.ordenes.dominio.EstadoOrden.PENDIENTE_BOLETO).completar("boleto-1"));
        codigos.put(id, "TKT1.qr-de-prueba");

        ticketera.v1.Orden orden = con(canal, "comprador", COMPRADOR).consultarOrden(consultar(ordenId)).getOrden();

        assertEquals(EstadoOrden.ESTADO_ORDEN_COMPLETADA, orden.getEstado());
        assertEquals("boleto-1", orden.getBoletoId());
        assertEquals("TKT1.qr-de-prueba", orden.getCodigoQr());
    }

    /** laOrdenDeOtroCompradorRespondeNotFound verifica que no se revela una orden ajena */
    @Test
    void laOrdenDeOtroCompradorRespondeNotFound() throws IOException {
        UUID reservaId = reservaVigente();
        ManagedChannel canal = servir();
        String ordenId = con(canal, "comprador", COMPRADOR).crearOrden(crear(reservaId)).getOrden().getOrdenId();

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(canal, "comprador", "otro-comprador").consultarOrden(consultar(ordenId)));

        assertEquals(Status.Code.NOT_FOUND, falla.getStatus().getCode());
        assertEquals("NO_ENCONTRADO", informacionDe(falla).getReason());
    }

    /** unaOrdenInexistenteRespondeNotFound verifica la consulta de un id que no existe */
    @Test
    void unaOrdenInexistenteRespondeNotFound() throws IOException {
        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(), "comprador", COMPRADOR).consultarOrden(consultar(UUID.randomUUID().toString())));

        assertEquals(Status.Code.NOT_FOUND, falla.getStatus().getCode());
        assertEquals("NO_ENCONTRADO", informacionDe(falla).getReason());
    }

    /** unIdQueNoEsUuidRespondeInvalidArgument verifica la validación de los ids de la solicitud */
    @Test
    void unIdQueNoEsUuidRespondeInvalidArgument() throws IOException {
        var cliente = con(servir(), "comprador", COMPRADOR);

        StatusRuntimeException sinUuid = assertThrows(StatusRuntimeException.class, () -> cliente.crearOrden(
                CrearOrdenRequest.newBuilder().setReservaId("reserva-1").setClaveIdempotencia("clave-1").build()));
        StatusRuntimeException vacio = assertThrows(StatusRuntimeException.class,
                () -> cliente.consultarOrden(consultar("")));

        assertEquals(Status.Code.INVALID_ARGUMENT, sinUuid.getStatus().getCode());
        assertEquals("ARGUMENTO_INVALIDO", informacionDe(sinUuid).getReason());
        assertEquals(Status.Code.INVALID_ARGUMENT, vacio.getStatus().getCode());
    }

    /** elStaffNoPuedeCrearOrdenes verifica que la matriz de permisos protege CrearOrden */
    @Test
    void elStaffNoPuedeCrearOrdenes() throws IOException {
        UUID reservaId = reservaVigente();

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(), "organizador-staff", COMPRADOR).crearOrden(crear(reservaId)));

        assertEquals(Status.Code.PERMISSION_DENIED, falla.getStatus().getCode());
        assertEquals(0, publicados.size());
    }

    /** unaFallaInesperadaRespondeErrorInternoSinLaCausa verifica que el detalle interno no llega al cliente */
    @Test
    void unaFallaInesperadaRespondeErrorInternoSinLaCausa() throws IOException {
        ReservasDeInventario rotas = soloVigentes((reservaId, compradorId) -> {
            throw new IllegalStateException("Connection to db.ejemplo.interno:5432 refused");
        });

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(rotas), "comprador", COMPRADOR).crearOrden(crear(UUID.randomUUID())));

        assertEquals(Status.Code.INTERNAL, falla.getStatus().getCode());
        assertEquals("ERROR_INTERNO", informacionDe(falla).getReason());
        assertFalse(falla.getStatus().getDescription().contains("db.ejemplo.interno"));
    }

    /** sinInventarioCrearOrdenRespondeUnavailableYNoGuardaNada verifica el código, el ErrorInfo y que no queda rastro */
    @Test
    void sinInventarioCrearOrdenRespondeUnavailableYNoGuardaNada() throws IOException {
        UUID reservaId = reservaVigente();
        ManagedChannel canal = servir(inventarioIntermitente(new AtomicBoolean(true), new AtomicInteger()));

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(canal, "comprador", COMPRADOR).crearOrden(crear(reservaId)));

        assertEquals(Status.Code.UNAVAILABLE, falla.getStatus().getCode());
        assertEquals("INVENTARIO_NO_DISPONIBLE", informacionDe(falla).getReason());
        assertEquals("ticketera.v1", informacionDe(falla).getDomain());
        assertFalse(falla.getStatus().getDescription().contains("db.ejemplo.interno"));
        assertTrue(ordenes.isEmpty());
        assertTrue(publicados.isEmpty());
    }

    /** alVolverInventarioElMismoReintentoCreaLaOrden verifica que el reintento con la misma reserva crea una sola orden */
    @Test
    void alVolverInventarioElMismoReintentoCreaLaOrden() throws IOException {
        UUID reservaId = reservaVigente();
        AtomicBoolean caido = new AtomicBoolean(true);
        var cliente = con(servir(inventarioIntermitente(caido, new AtomicInteger())), "comprador", COMPRADOR);

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> cliente.crearOrden(crear(reservaId)));
        assertEquals(Status.Code.UNAVAILABLE, falla.getStatus().getCode());
        caido.set(false);
        ticketera.v1.Orden orden = cliente.crearOrden(crear(reservaId)).getOrden();

        assertEquals(reservaId.toString(), orden.getReservaId());
        assertEquals(EstadoOrden.ESTADO_ORDEN_PENDIENTE_PAGO, orden.getEstado());
        assertEquals(1, ordenes.size());
        assertEquals(1, publicados.size());
    }

    /** conLaOrdenYaCreadaRespondeSinLlamarAInventario verifica que una orden existente no depende de Inventario */
    @Test
    void conLaOrdenYaCreadaRespondeSinLlamarAInventario() throws IOException {
        UUID reservaId = reservaVigente();
        AtomicBoolean caido = new AtomicBoolean(false);
        AtomicInteger llamadas = new AtomicInteger();
        var cliente = con(servir(inventarioIntermitente(caido, llamadas)), "comprador", COMPRADOR);
        String primera = cliente.crearOrden(crear(reservaId)).getOrden().getOrdenId();
        caido.set(true);

        String repetida = cliente.crearOrden(crear(reservaId)).getOrden().getOrdenId();

        assertEquals(primera, repetida);
        assertEquals(1, llamadas.get());
        assertEquals(1, publicados.size());
    }

    /** inventarioIntermitente arma un Inventario que cuenta sus consultas y, caído, no da respuesta */
    private ReservasDeInventario inventarioIntermitente(AtomicBoolean caido, AtomicInteger llamadas) {
        return soloVigentes((reservaId, compradorId) -> {
            llamadas.incrementAndGet();
            if (caido.get()) {
                throw new InventarioSinRespuesta("obtenerVigente", Status.Code.UNAVAILABLE,
                        new IllegalStateException("Connection to db.ejemplo.interno:5432 refused"));
            }
            return vigentes.get(reservaId);
        });
    }

    /** reservaVigente registra una reserva vigente del comprador de la prueba en la zona vip */
    private UUID reservaVigente() {
        UUID reservaId = UUID.randomUUID();
        vigentes.put(reservaId, new ReservaVigente(reservaId, "evento-1", "A-1", "vip", AHORA.plusSeconds(540)));
        return reservaId;
    }

    /** servir levanta el servicio con el puerto de Inventario que responde las reservas vigentes de la prueba */
    private ManagedChannel servir() throws IOException {
        return servir(soloVigentes((reservaId, compradorId) -> Optional.ofNullable(vigentes.get(reservaId))
                .filter(r -> COMPRADOR.equals(compradorId))
                .orElseThrow(() -> new ErrorOrdenes(Motivo.RESERVA_NO_VIGENTE, "la reserva venció"))));
    }

    /** soloVigentes arma un puerto de Inventario que solo valida reservas, que es lo único que usa CrearOrden */
    private static ReservasDeInventario soloVigentes(BiFunction<UUID, String, ReservaVigente> vigente) {
        return new ReservasDeInventario() {
            @Override
            public ReservaVigente obtenerVigente(UUID reservaId, String compradorId) {
                return vigente.apply(reservaId, compradorId);
            }

            @Override
            public Confirmacion confirmar(UUID reservaId, UUID ordenId) {
                throw new UnsupportedOperationException("el servicio gRPC no confirma reservas");
            }

            @Override
            public void liberar(UUID reservaId) {
                throw new UnsupportedOperationException("el servicio gRPC no libera reservas");
            }
        };
    }

    /** servir levanta el servicio con los casos de uso reales sobre dobles en memoria */
    private ManagedChannel servir(ReservasDeInventario reservas) throws IOException {
        Clock reloj = Clock.fixed(AHORA, ZoneOffset.UTC);
        RepositorioOrdenes repositorio = new RepositorioOrdenes() {
            @Override
            public boolean insertarSiNoExiste(Orden orden) {
                return buscarPorReserva(orden.reservaId()).isEmpty() && ordenes.put(orden.ordenId(), orden) == null;
            }

            @Override
            public Optional<Orden> buscar(UUID ordenId) {
                return Optional.ofNullable(ordenes.get(ordenId));
            }

            @Override
            public Optional<Orden> buscarPorReserva(UUID reservaId) {
                return ordenes.values().stream().filter(o -> o.reservaId().equals(reservaId)).findFirst();
            }

            @Override
            public boolean transicionar(UUID ordenId, ticketera.ordenes.dominio.EstadoOrden desde,
                    ticketera.ordenes.dominio.EstadoOrden hacia, String motivo, Instant ahora) {
                throw new UnsupportedOperationException("el servicio gRPC no mueve la Saga");
            }

            @Override
            public boolean completar(UUID ordenId, String boletoId, Instant ahora) {
                throw new UnsupportedOperationException("el servicio gRPC no mueve la Saga");
            }

            @Override
            public void marcarCobroSolicitado(UUID ordenId, Instant ahora) {
                throw new UnsupportedOperationException("el servicio gRPC no pide cobros");
            }

            @Override
            public List<Orden> sinCobroSolicitado(Instant ahora, int limite) {
                return List.of();
            }

            @Override
            public List<Orden> detenidas(Instant sinCambiosDesde, int limite,
                    java.util.Set<ticketera.ordenes.dominio.EstadoOrden> estados) {
                return List.of();
            }

            @Override
            public List<Orden> conLiberacionPendiente(Instant sinCambiosDesde, int limite) {
                return List.of();
            }

            @Override
            public boolean terminarLiberacion(UUID ordenId, Instant ahora) {
                throw new UnsupportedOperationException("el servicio gRPC no libera reservas");
            }

            @Override
            public Optional<String> correlacion(UUID ordenId) {
                return Optional.empty();
            }
        };
        BoletosDeNotificaciones boletos = new BoletosDeNotificaciones() {
            @Override
            public String emitir(Orden orden) {
                throw new UnsupportedOperationException("el servicio gRPC no emite boletos");
            }

            @Override
            public Optional<String> codigoQr(UUID ordenId) {
                return Optional.ofNullable(codigos.get(ordenId));
            }
        };
        Transacciones transacciones = new Transacciones() {
            /** ejecutar corre el trabajo sin transacción, porque los dobles en memoria no la necesitan */
            @Override
            public <T> T ejecutar(Supplier<T> trabajo) {
                return trabajo.get();
            }
        };
        ServicioDeOrdenes servicio = new ServicioDeOrdenes(
                new CrearOrden(reservas, (evento, zona) -> Optional.of(new Dinero("GTQ", 45_000)), repositorio,
                        publicados::add, transacciones, reloj),
                new ConsultarOrden(repositorio, boletos));
        InterceptorDeSeguridad interceptor = new InterceptorDeSeguridad(new ValidadorDeToken(emisor.propiedades()));
        String nombre = InProcessServerBuilder.generateName();
        Server servidor = InProcessServerBuilder.forName(nombre)
                .directExecutor()
                .addService(ServerInterceptors.intercept(servicio, interceptor))
                .build()
                .start();
        ManagedChannel canal = InProcessChannelBuilder.forName(nombre).directExecutor().build();
        recursos.add(servidor::shutdownNow);
        recursos.add(canal::shutdownNow);
        return canal;
    }

    /** con crea un cliente que envía un token válido con el rol y el sub indicados */
    private static OrdenesServiceGrpc.OrdenesServiceBlockingStub con(ManagedChannel canal, String rol, String sub) {
        Map<String, Object> reclamos = EmisorDePrueba.reclamos(rol);
        reclamos.put("sub", sub);
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, reclamos));
        return OrdenesServiceGrpc.newBlockingStub(canal)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    /** crear arma la solicitud de CrearOrden de una reserva, siempre con la misma clave */
    private static CrearOrdenRequest crear(UUID reservaId) {
        return CrearOrdenRequest.newBuilder()
                .setReservaId(reservaId.toString())
                .setClaveIdempotencia("clave-1")
                .build();
    }

    /** consultar arma la solicitud de ConsultarOrden */
    private static ConsultarOrdenRequest consultar(String ordenId) {
        return ConsultarOrdenRequest.newBuilder().setOrdenId(ordenId).build();
    }

    /** informacionDe extrae el ErrorInfo de una respuesta de error */
    private static ErrorInfo informacionDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetails(0).unpack(ErrorInfo.class);
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
    }
}
