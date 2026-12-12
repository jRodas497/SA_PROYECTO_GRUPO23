package ticketera.inventario.adaptador.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import ticketera.inventario.aplicacion.ConsultarDisponibilidad;
import ticketera.inventario.aplicacion.ReservarAsiento;
import ticketera.inventario.aplicacion.puertos.PublicadorEventos;
import ticketera.inventario.aplicacion.puertos.RepositorioAsientos;
import ticketera.inventario.aplicacion.puertos.RepositorioReservas;
import ticketera.inventario.aplicacion.puertos.Transacciones;
import ticketera.inventario.dominio.AsientoEvento;
import ticketera.inventario.dominio.EstadoAsiento;
import ticketera.inventario.dominio.EventoInventario;
import ticketera.inventario.dominio.Reserva;
import ticketera.inventario.dominio.ReservaCreada;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;
import ticketera.plataforma.seguridad.ValidadorDeToken;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;
import ticketera.v1.ReservarAsientoRequest;
import ticketera.v1.ReservarAsientoResponse;

/** ServicioDeInventarioTest comprueba el servicio en un servidor gRPC en proceso detrás del interceptor de seguridad */
class ServicioDeInventarioTest {

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    /** AHORA es el instante fijo del reloj de los casos de uso */
    private static final Instant AHORA = Instant.parse("2026-12-11T15:00:00Z");

    /** EVENTO es el evento con asientos de la prueba */
    private static final String EVENTO = "evento-1";

    private static EmisorDePrueba emisor;

    private final AsientosEnMemoria asientos = new AsientosEnMemoria();
    private final ReservasEnMemoria reservas = new ReservasEnMemoria();
    private final List<EventoInventario> publicados = new ArrayList<>();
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

    /** reservarDevuelveLaReservaActivaAlSubDelTokenYRegistraElEvento verifica la respuesta y el evento de la Outbox */
    @Test
    void reservarDevuelveLaReservaActivaAlSubDelTokenYRegistraElEvento() throws IOException {
        sembrar("A-1", "A-2");

        ReservarAsientoResponse respuesta = con(servir(asientos), "comprador").reservarAsiento(pedir("A-1", "req-1"));

        UUID reservaId = UUID.fromString(respuesta.getReservaId());
        assertEquals(ticketera.v1.EstadoReserva.ESTADO_RESERVA_ACTIVA, respuesta.getEstado());
        assertEquals(AHORA.plus(Reserva.DURACION).getEpochSecond(), respuesta.getExpiresAt().getSeconds());
        assertEquals("usuario-de-prueba", reservas.buscar(reservaId).orElseThrow().compradorId());
        ReservaCreada creada = assertInstanceOf(ReservaCreada.class, publicados.getFirst());
        assertEquals(reservaId, creada.reservaId());
        assertEquals("usuario-de-prueba", creada.compradorId());
    }

    /** elMismoRequestIdDevuelveLaMismaReservaSinOtroEvento verifica la idempotencia del reintento */
    @Test
    void elMismoRequestIdDevuelveLaMismaReservaSinOtroEvento() throws IOException {
        sembrar("A-1");
        var cliente = con(servir(asientos), "comprador");

        String primera = cliente.reservarAsiento(pedir("A-1", "req-1")).getReservaId();
        String reintento = cliente.reservarAsiento(pedir("A-1", "req-1")).getReservaId();

        assertEquals(primera, reintento);
        assertEquals(1, publicados.size());
    }

    /** unAsientoOcupadoRespondeFailedPreconditionConSuRazon verifica el error de una segunda reserva */
    @Test
    void unAsientoOcupadoRespondeFailedPreconditionConSuRazon() throws IOException {
        sembrar("A-1");
        var cliente = con(servir(asientos), "comprador");
        cliente.reservarAsiento(pedir("A-1", "req-1"));

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> cliente.reservarAsiento(pedir("A-1", "req-2")));

        assertEquals(Status.Code.FAILED_PRECONDITION, falla.getStatus().getCode());
        assertEquals("ASIENTO_NO_DISPONIBLE", informacionDe(falla).getReason());
        assertEquals("ticketera.v1", informacionDe(falla).getDomain());
    }

    /** unAsientoInexistenteRespondeNotFound verifica el error de un asiento que el evento no tiene */
    @Test
    void unAsientoInexistenteRespondeNotFound() throws IOException {
        sembrar("A-1");

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(asientos), "comprador").reservarAsiento(pedir("Z-9", "req-1")));

        assertEquals(Status.Code.NOT_FOUND, falla.getStatus().getCode());
        assertEquals("NO_ENCONTRADO", informacionDe(falla).getReason());
    }

    /** sinRequestIdRespondeInvalidArgument verifica que la validación del caso de uso llega como INVALID_ARGUMENT */
    @Test
    void sinRequestIdRespondeInvalidArgument() throws IOException {
        sembrar("A-1");

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(asientos), "comprador").reservarAsiento(pedir("A-1", "")));

        assertEquals(Status.Code.INVALID_ARGUMENT, falla.getStatus().getCode());
        assertEquals("ARGUMENTO_INVALIDO", informacionDe(falla).getReason());
    }

    /** unRolSinPermisoDeCompraNoPuedeReservar verifica la matriz de permisos con un token válido de staff */
    @Test
    void unRolSinPermisoDeCompraNoPuedeReservar() throws IOException {
        sembrar("A-1");

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(asientos), "organizador-staff").reservarAsiento(pedir("A-1", "req-1")));

        assertEquals(Status.Code.PERMISSION_DENIED, falla.getStatus().getCode());
        assertTrue(publicados.isEmpty());
    }

    /** sinTokenNoSeConsultaLaDisponibilidad verifica que la llamada no llega al caso de uso */
    @Test
    void sinTokenNoSeConsultaLaDisponibilidad() throws IOException {
        var cliente = InventarioServiceGrpc.newBlockingStub(servir(asientos));

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> cliente.obtenerDisponibilidad(consulta(EVENTO)));

        assertEquals(Status.Code.UNAUTHENTICATED, falla.getStatus().getCode());
        assertEquals("TOKEN_INVALIDO", informacionDe(falla).getReason());
    }

    /** laDisponibilidadMuestraCadaAsientoConSuEstado verifica la traducción de los asientos después de una reserva */
    @Test
    void laDisponibilidadMuestraCadaAsientoConSuEstado() throws IOException {
        sembrar("A-1", "A-2");
        var canal = servir(asientos);
        con(canal, "comprador").reservarAsiento(pedir("A-1", "req-1"));

        ObtenerDisponibilidadResponse respuesta = con(canal, "organizador-staff").obtenerDisponibilidad(consulta(EVENTO));

        assertEquals(2, respuesta.getAsientosCount());
        var primero = respuesta.getAsientos(0);
        assertEquals("A-1", primero.getAsientoId());
        assertEquals("zona-1", primero.getZonaId());
        assertEquals("A", primero.getFila());
        assertEquals(1, primero.getNumero());
        assertEquals(ticketera.v1.EstadoAsiento.ESTADO_ASIENTO_RESERVADO, primero.getEstado());
        assertEquals(ticketera.v1.EstadoAsiento.ESTADO_ASIENTO_DISPONIBLE, respuesta.getAsientos(1).getEstado());
    }

    /** unaFallaInesperadaRespondeErrorInternoSinLaCausa verifica que el texto de la causa no llega al cliente */
    @Test
    void unaFallaInesperadaRespondeErrorInternoSinLaCausa() throws IOException {
        AsientosEnMemoria rotos = new AsientosEnMemoria() {
            /** listar simula que la base de datos no responde */
            @Override
            public List<AsientoEvento> listar(String eventoId) {
                throw new IllegalStateException("Connection to db.ejemplo.interno:5432 refused");
            }
        };

        StatusRuntimeException falla = assertThrows(StatusRuntimeException.class,
                () -> con(servir(rotos), "comprador").obtenerDisponibilidad(consulta(EVENTO)));

        assertEquals(Status.Code.INTERNAL, falla.getStatus().getCode());
        assertEquals("ERROR_INTERNO", informacionDe(falla).getReason());
        assertTrue(!falla.getStatus().getDescription().contains("db.ejemplo.interno"));
    }

    /** sembrar crea asientos disponibles de la fila A en la zona 1 del evento de la prueba */
    private void sembrar(String... ids) {
        for (int i = 0; i < ids.length; i++) {
            asientos.guardar(new AsientoEvento(EVENTO, ids[i], "zona-1", "General", "A", i + 1,
                    EstadoAsiento.DISPONIBLE, null));
        }
    }

    /** servir levanta el servicio con los casos de uso reales sobre los dobles en memoria */
    private ManagedChannel servir(RepositorioAsientos repositorio) throws IOException {
        Clock reloj = Clock.fixed(AHORA, ZoneOffset.UTC);
        PublicadorEventos publicador = publicados::add;
        Transacciones transacciones = new Transacciones() {
            /** ejecutar corre el trabajo sin transacción, porque los dobles en memoria no la necesitan */
            @Override
            public <T> T ejecutar(Supplier<T> trabajo) {
                return trabajo.get();
            }
        };
        ServicioDeInventario servicio = new ServicioDeInventario(new ConsultarDisponibilidad(repositorio),
                new ReservarAsiento(repositorio, reservas, publicador, transacciones, reloj));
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

    /** con crea un cliente que envía un token válido del rol indicado */
    private static InventarioServiceGrpc.InventarioServiceBlockingStub con(ManagedChannel canal, String rol) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos(rol)));
        return InventarioServiceGrpc.newBlockingStub(canal)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    /** pedir arma la solicitud de reserva de un asiento del evento de la prueba */
    private static ReservarAsientoRequest pedir(String asientoId, String requestId) {
        return ReservarAsientoRequest.newBuilder()
                .setEventoId(EVENTO)
                .setAsientoId(asientoId)
                .setRequestId(requestId)
                .build();
    }

    /** consulta arma la solicitud de disponibilidad de un evento */
    private static ObtenerDisponibilidadRequest consulta(String eventoId) {
        return ObtenerDisponibilidadRequest.newBuilder().setEventoId(eventoId).build();
    }

    /** informacionDe extrae el ErrorInfo de una respuesta de error */
    private static ErrorInfo informacionDe(StatusRuntimeException falla) {
        try {
            return StatusProto.fromThrowable(falla).getDetails(0).unpack(ErrorInfo.class);
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
    }

    /** AsientosEnMemoria guarda los asientos de la prueba con las mismas condiciones que las consultas SQL */
    private static class AsientosEnMemoria implements RepositorioAsientos {

        private final Map<String, AsientoEvento> porClave = new LinkedHashMap<>();

        /** guardar agrega o reemplaza un asiento */
        void guardar(AsientoEvento asiento) {
            porClave.put(asiento.eventoId() + "/" + asiento.asientoId(), asiento);
        }

        @Override
        public Optional<AsientoEvento> buscar(String eventoId, String asientoId) {
            return Optional.ofNullable(porClave.get(eventoId + "/" + asientoId));
        }

        @Override
        public List<AsientoEvento> listar(String eventoId) {
            return porClave.values().stream().filter(a -> a.eventoId().equals(eventoId)).toList();
        }

        @Override
        public Map<String, Long> disponiblesPorZona(String eventoId) {
            return listar(eventoId).stream()
                    .filter(a -> a.estado() == EstadoAsiento.DISPONIBLE)
                    .collect(Collectors.groupingBy(AsientoEvento::zonaId, Collectors.counting()));
        }

        @Override
        public int insertarSiNoExisten(List<AsientoEvento> nuevos) {
            int insertados = 0;
            for (AsientoEvento asiento : nuevos) {
                if (buscar(asiento.eventoId(), asiento.asientoId()).isEmpty()) {
                    guardar(asiento);
                    insertados++;
                }
            }
            return insertados;
        }

        @Override
        public boolean reservarSiDisponible(String eventoId, String asientoId, UUID reservaId) {
            Optional<AsientoEvento> asiento = buscar(eventoId, asientoId);
            if (asiento.isEmpty() || asiento.get().estado() != EstadoAsiento.DISPONIBLE) {
                return false;
            }
            guardar(asiento.get().reservar(reservaId));
            return true;
        }

        @Override
        public boolean venderSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
            throw new UnsupportedOperationException("el servicio gRPC no vende asientos");
        }

        @Override
        public boolean liberarSiReservadoPor(String eventoId, String asientoId, UUID reservaId) {
            throw new UnsupportedOperationException("el servicio gRPC no libera asientos");
        }
    }

    /** ReservasEnMemoria guarda las reservas de la prueba; solo implementa lo que usa ReservarAsiento */
    private static final class ReservasEnMemoria implements RepositorioReservas {

        private final Map<UUID, Reserva> porId = new LinkedHashMap<>();

        @Override
        public void insertar(Reserva reserva) {
            porId.put(reserva.reservaId(), reserva);
        }

        @Override
        public Optional<Reserva> buscar(UUID reservaId) {
            return Optional.ofNullable(porId.get(reservaId));
        }

        @Override
        public Optional<Reserva> buscarPorSolicitud(String compradorId, String requestId) {
            return porId.values().stream()
                    .filter(r -> r.compradorId().equals(compradorId) && r.requestId().equals(requestId))
                    .findFirst();
        }

        @Override
        public boolean confirmarSiVigente(UUID reservaId, UUID ordenId, Instant ahora) {
            throw new UnsupportedOperationException("el servicio gRPC no confirma reservas");
        }

        @Override
        public boolean liberarSiActiva(UUID reservaId, Instant ahora) {
            throw new UnsupportedOperationException("el servicio gRPC no libera reservas");
        }

        @Override
        public boolean expirarSiVencida(UUID reservaId, Instant ahora) {
            throw new UnsupportedOperationException("el servicio gRPC no expira reservas");
        }

        @Override
        public List<UUID> vencidas(Instant ahora, int limite) {
            throw new UnsupportedOperationException("el servicio gRPC no busca reservas vencidas");
        }
    }
}
