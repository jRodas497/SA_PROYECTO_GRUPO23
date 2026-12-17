package ticketera.plataforma.resiliencia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;

/** InterceptorDeLimiteTest comprueba en un servidor en memoria cómo el límite admite, rechaza y devuelve lugares */
class InterceptorDeLimiteTest {

    private final SimpleMeterRegistry registro = new SimpleMeterRegistry();
    private final ExecutorService hilos = Executors.newCachedThreadPool();
    private final CountDownLatch soltar = new CountDownLatch(1);
    private final AtomicInteger entradas = new AtomicInteger();
    private final AtomicInteger simultaneas = new AtomicInteger();
    private final AtomicInteger maximo = new AtomicInteger();
    private final HealthStatusManager salud = new HealthStatusManager();
    private final List<ListenableFuture<ObtenerDisponibilidadResponse>> pendientes = new ArrayList<>();
    private volatile boolean bloquear;
    private volatile boolean fallar;
    private volatile boolean lanzar;
    private volatile int activasAlResponder = -1;
    private volatile long pausaMs;
    private InterceptorDeLimite limite;
    private Server servidor;
    private ManagedChannel canal;
    private InventarioServiceGrpc.InventarioServiceBlockingStub cliente;

    /** detener libera las llamadas retenidas y cierra el canal, el servidor y los hilos */
    @AfterEach
    void detener() {
        soltar.countDown();
        pendientes.forEach(llamada -> llamada.cancel(true));
        if (canal != null) {
            canal.shutdownNow();
        }
        if (servidor != null) {
            servidor.shutdownNow();
        }
        hilos.shutdownNow();
    }

    /** elExcesoSeRechazaDeInmediatoYNoLlegaAlServicio verifica el código, la razón y que no se espera lugar */
    @Test
    void elExcesoSeRechazaDeInmediatoYNoLlegaAlServicio() {
        arrancar(1);
        retener(1);

        long inicio = System.nanoTime();
        StatusRuntimeException rechazo = assertThrows(StatusRuntimeException.class,
                () -> cliente.withDeadlineAfter(5, TimeUnit.SECONDS).obtenerDisponibilidad(peticion()));
        long espera = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicio);

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, rechazo.getStatus().getCode());
        assertEquals("MONOLITO_SATURADO", razonDe(rechazo));
        assertTrue(espera < 1_000);
        assertEquals(1, entradas.get());
        assertEquals(1, limite.activas());
    }

    /** elLugarVuelveAEstarDisponibleCuandoTerminaLaLlamada verifica que tras soltar la retenida se admite otra */
    @Test
    void elLugarVuelveAEstarDisponibleCuandoTerminaLaLlamada() {
        arrancar(1);
        retener(1);
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, assertThrows(StatusRuntimeException.class,
                () -> cliente.obtenerDisponibilidad(peticion())).getStatus().getCode());

        bloquear = false;
        soltar.countDown();
        esperar(() -> limite.activas() == 0);

        assertNotNull(cliente.obtenerDisponibilidad(peticion()));
        assertEquals(0, limite.activas());
    }

    /** devuelveElLugarUnaSolaVezCuandoElServicioResponde verifica que el contador no queda por debajo de cero */
    @Test
    void devuelveElLugarUnaSolaVezCuandoElServicioResponde() {
        arrancar(2);

        for (int i = 0; i < 5; i++) {
            cliente.obtenerDisponibilidad(peticion());
        }
        esperar(() -> limite.activas() == 0);
        bloquear = true;
        retener(2);

        assertEquals(2, limite.activas());
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, assertThrows(StatusRuntimeException.class,
                () -> cliente.obtenerDisponibilidad(peticion())).getStatus().getCode());
    }

    /** devuelveElLugarCuandoElServicioTerminaConError verifica el cierre con un estado distinto de OK */
    @Test
    void devuelveElLugarCuandoElServicioTerminaConError() {
        arrancar(1);
        fallar = true;

        for (int i = 0; i < 3; i++) {
            assertEquals(Status.Code.INTERNAL, assertThrows(StatusRuntimeException.class,
                () -> cliente.obtenerDisponibilidad(peticion())).getStatus().getCode());
        }

        esperar(() -> limite.activas() == 0);
        assertEquals(0, limite.activas());
    }

    /** elLugarSeDevuelveCuandoElClienteCancelaYElServicioTermina verifica el aviso de cancelación del servidor */
    @Test
    void elLugarSeDevuelveCuandoElClienteCancelaYElServicioTermina() {
        arrancar(1);
        retener(1);

        pendientes.forEach(llamada -> llamada.cancel(true));

        assertEquals(1, limite.activas());
        soltar.countDown();
        esperar(() -> limite.activas() == 0);
        assertEquals(0, limite.activas());
    }

    /** elLugarYaEstaLibreCuandoElServicioTerminaDeResponder verifica que se devuelve antes de responder al cliente */
    @Test
    void elLugarYaEstaLibreCuandoElServicioTerminaDeResponder() {
        arrancar(1);

        cliente.obtenerDisponibilidad(peticion());

        esperar(() -> activasAlResponder != -1);
        assertEquals(0, activasAlResponder);
    }

    /** elLugarSeDevuelveCuandoElServicioLanzaUnaExcepcion verifica el cierre que hace la biblioteca por su cuenta */
    @Test
    void elLugarSeDevuelveCuandoElServicioLanzaUnaExcepcion() {
        arrancar(1);
        lanzar = true;

        for (int i = 0; i < 3; i++) {
            assertEquals(Status.Code.UNKNOWN, assertThrows(StatusRuntimeException.class,
                () -> cliente.obtenerDisponibilidad(peticion())).getStatus().getCode());
            esperar(() -> limite.activas() == 0);
        }

        assertEquals(0, limite.activas());
    }

    /** elLugarSeDevuelveCuandoElClienteCancelaUnaLlamadaQueNuncaSeCierra verifica el aviso de cancelación solo */
    @Test
    void elLugarSeDevuelveCuandoElClienteCancelaUnaLlamadaQueNuncaSeCierra() {
        ServerInterceptor quedaColgada = new ServerInterceptor() {
            /** interceptCall acepta la llamada sin responderla ni cerrarla */
            @Override
            public <S, R> ServerCall.Listener<S> interceptCall(
                    ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
                return new ServerCall.Listener<>() {
                };
            }
        };
        arrancar(1, quedaColgada);
        pendientes.add(InventarioServiceGrpc.newFutureStub(canal).obtenerDisponibilidad(peticion()));
        esperar(() -> limite.activas() == 1);

        pendientes.forEach(llamada -> llamada.cancel(true));

        esperar(() -> limite.activas() == 0);
        assertEquals(0, limite.activas());
    }

    /** devuelveElLugarCuandoStartCallLanzaUnaExcepcion verifica el caso en que la llamada no llega a empezar */
    @Test
    void devuelveElLugarCuandoStartCallLanzaUnaExcepcion() {
        ServerInterceptor quePasaLanzando = new ServerInterceptor() {
            /** interceptCall lanza una excepción en lugar de iniciar la llamada */
            @Override
            public <S, R> ServerCall.Listener<S> interceptCall(
                    ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
                throw new IllegalStateException("no se puede iniciar");
            }
        };
        arrancar(1, quePasaLanzando);

        for (int i = 0; i < 3; i++) {
            assertNotEquals(Status.Code.RESOURCE_EXHAUSTED, assertThrows(StatusRuntimeException.class,
                () -> cliente.obtenerDisponibilidad(peticion())).getStatus().getCode());
        }

        esperar(() -> limite.activas() == 0);
        assertEquals(0, limite.activas());
        assertEquals(0, registro.get("ticketera.resiliencia.entrada.rechazos").tag("name", "prueba").counter().count());
    }

    /** nuncaHayMasLlamadasActivasQueElLimite verifica el máximo de llamadas dentro del servicio con muchos hilos */
    @Test
    void nuncaHayMasLlamadasActivasQueElLimite() throws Exception {
        int maximoPermitido = 4;
        arrancar(maximoPermitido);
        pausaMs = 10;
        AtomicInteger admitidas = new AtomicInteger();
        AtomicInteger rechazadas = new AtomicInteger();
        int hilosDeCliente = 24;
        int llamadasPorHilo = 15;
        CountDownLatch salida = new CountDownLatch(1);
        List<Future<?>> ejecuciones = new ArrayList<>();
        for (int h = 0; h < hilosDeCliente; h++) {
            ejecuciones.add(hilos.submit(() -> {
                salida.await();
                for (int i = 0; i < llamadasPorHilo; i++) {
                    try {
                        cliente.obtenerDisponibilidad(peticion());
                        admitidas.incrementAndGet();
                    } catch (StatusRuntimeException falla) {
                        assertEquals(Status.Code.RESOURCE_EXHAUSTED, falla.getStatus().getCode());
                        rechazadas.incrementAndGet();
                    }
                }
                return null;
            }));
        }
        salida.countDown();
        for (Future<?> ejecucion : ejecuciones) {
            ejecucion.get(30, TimeUnit.SECONDS);
        }

        assertTrue(maximo.get() <= maximoPermitido);
        assertEquals(hilosDeCliente * llamadasPorHilo, admitidas.get() + rechazadas.get());
        assertTrue(admitidas.get() > 0);
        assertTrue(rechazadas.get() > 0);
        assertEquals(admitidas.get(), entradas.get());
        esperar(() -> limite.activas() == 0);
    }

    /** laSaludNoCuentaNiSeRechazaConElLimiteLleno verifica que las sondas responden con el servicio saturado */
    @Test
    void laSaludNoCuentaNiSeRechazaConElLimiteLleno() {
        arrancar(1);
        retener(1);
        HealthGrpc.HealthBlockingStub sonda = HealthGrpc.newBlockingStub(canal);

        for (int i = 0; i < 5; i++) {
            assertEquals(HealthCheckResponse.ServingStatus.SERVING,
                    sonda.check(HealthCheckRequest.getDefaultInstance()).getStatus());
        }

        assertEquals(1, limite.activas());
        assertEquals(0, registro.get("ticketera.resiliencia.entrada.rechazos").tag("name", "prueba").counter().count());
    }

    /** unLimiteMenorQueUnoNoSeAcepta verifica el mensaje y que no se crea el interceptor */
    @Test
    void unLimiteMenorQueUnoNoSeAcepta() {
        for (int invalido : new int[] {0, -1, Integer.MIN_VALUE}) {
            IllegalArgumentException falla = assertThrows(IllegalArgumentException.class,
                    () -> new InterceptorDeLimite(invalido, registro, "prueba"));
            assertTrue(falla.getMessage().contains("al menos 1"), falla.getMessage());
            assertTrue(falla.getMessage().contains(Integer.toString(invalido)), falla.getMessage());
        }
    }

    /** lasMetricasLlevenLaEtiquetaNameYNoLaEtiquetaServicio verifica las tres series y sus valores */
    @Test
    void lasMetricasLlevenLaEtiquetaNameYNoLaEtiquetaServicio() {
        arrancar(2);
        retener(2);
        assertThrows(StatusRuntimeException.class, () -> cliente.obtenerDisponibilidad(peticion()));
        assertThrows(StatusRuntimeException.class, () -> cliente.obtenerDisponibilidad(peticion()));

        assertEquals(2.0,
                registro.get("ticketera.resiliencia.entrada.rechazos").tag("name", "prueba").counter().count());
        assertEquals(2.0, registro.get("ticketera.resiliencia.entrada.activas").tag("name", "prueba").gauge().value());
        assertEquals(2.0, registro.get("ticketera.resiliencia.entrada.limite").tag("name", "prueba").gauge().value());
        registro.getMeters().stream()
                .filter(medidor -> medidor.getId().getName().startsWith("ticketera.resiliencia.entrada"))
                .forEach(medidor -> assertNull(medidor.getId().getTag("servicio")));
    }

    /** arrancar levanta el servidor en memoria con el límite indicado y los interceptores que van por dentro */
    private void arrancar(int maximoDeLlamadas, ServerInterceptor... interiores) {
        limite = new InterceptorDeLimite(maximoDeLlamadas, registro, "prueba");
        ServerInterceptor[] cadena = new ServerInterceptor[interiores.length + 1];
        System.arraycopy(interiores, 0, cadena, 0, interiores.length);
        cadena[interiores.length] = limite;
        String nombre = InProcessServerBuilder.generateName();
        try {
            servidor = InProcessServerBuilder.forName(nombre)
                    .executor(hilos)
                    .addService(ServerInterceptors.intercept(servicio(), cadena))
                    .addService(ServerInterceptors.intercept(salud.getHealthService(), limite))
                    .build()
                    .start();
        } catch (IOException falla) {
            throw new IllegalStateException(falla);
        }
        canal = InProcessChannelBuilder.forName(nombre).executor(hilos).build();
        cliente = InventarioServiceGrpc.newBlockingStub(canal);
    }

    /** servicio crea el servicio de prueba, que puede retener la llamada, esperar un poco o terminar con error */
    private InventarioServiceGrpc.InventarioServiceImplBase servicio() {
        return new InventarioServiceGrpc.InventarioServiceImplBase() {
            /** obtenerDisponibilidad cuenta la entrada y responde según lo que la prueba haya preparado */
            @Override
            public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
                    StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
                entradas.incrementAndGet();
                maximo.accumulateAndGet(simultaneas.incrementAndGet(), Math::max);
                try {
                    if (bloquear) {
                        soltar.await(30, TimeUnit.SECONDS);
                    } else if (pausaMs > 0) {
                        Thread.sleep(pausaMs);
                    }
                } catch (InterruptedException interrumpida) {
                    Thread.currentThread().interrupt();
                } finally {
                    simultaneas.decrementAndGet();
                }
                if (lanzar) {
                    throw new IllegalStateException("falla del servicio");
                }
                if (fallar) {
                    respuesta.onError(Status.INTERNAL.asRuntimeException());
                    return;
                }
                respuesta.onNext(ObtenerDisponibilidadResponse.getDefaultInstance());
                respuesta.onCompleted();
                activasAlResponder = limite.activas();
            }
        };
    }

    /** retener deja la cantidad indicada de llamadas dentro del servicio sin terminar y espera a que entren */
    private void retener(int cantidad) {
        bloquear = true;
        for (int i = 0; i < cantidad; i++) {
            pendientes.add(InventarioServiceGrpc.newFutureStub(canal).obtenerDisponibilidad(peticion()));
        }
        esperar(() -> simultaneas.get() == cantidad);
    }

    /** esperar vuelve cuando se cumple la condición y falla si no ocurre en cinco segundos */
    private static void esperar(BooleanSupplier condicion) {
        long limiteDeTiempo = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condicion.getAsBoolean()) {
            if (System.nanoTime() > limiteDeTiempo) {
                throw new AssertionError("La condición no se cumplió a tiempo");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException interrumpida) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrumpida);
            }
        }
    }

    /** peticion arma una consulta de disponibilidad cualquiera */
    private static ObtenerDisponibilidadRequest peticion() {
        return ObtenerDisponibilidadRequest.newBuilder().setEventoId("evento").build();
    }

    /** razonDe extrae la razón del ErrorInfo de una respuesta de error */
    private static String razonDe(StatusRuntimeException falla) {
        try {
            for (Any detalle : StatusProto.fromThrowable(falla).getDetailsList()) {
                if (detalle.is(ErrorInfo.class)) {
                    return detalle.unpack(ErrorInfo.class).getReason();
                }
            }
        } catch (InvalidProtocolBufferException ilegible) {
            throw new AssertionError("El detalle no es un ErrorInfo", ilegible);
        }
        throw new AssertionError("La respuesta no trae un ErrorInfo");
    }
}
