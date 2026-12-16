package ticketera.plataforma.observabilidad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.grpc.server.service.GrpcServiceConfigurer;
import org.springframework.grpc.server.service.GrpcServiceDiscoverer;
import ticketera.plataforma.seguridad.ConfiguracionDeSeguridad;
import ticketera.plataforma.seguridad.EmisorDePrueba;
import ticketera.plataforma.seguridad.InterceptorDeSeguridad;
import ticketera.plataforma.seguridad.PropiedadesDeSeguridad;
import ticketera.plataforma.seguridad.RegistroCapturado;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;

/** CorrelacionConSeguridadTest comprueba el id de correlación con los interceptores ensamblados como en la aplicación */
class CorrelacionConSeguridadTest {

    /** CABECERA es la clave de metadata del id */
    private static final Metadata.Key<String> CABECERA =
            Metadata.Key.of(Correlacion.CABECERA, Metadata.ASCII_STRING_MARSHALLER);

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    private static EmisorDePrueba emisor;
    private static ConfigurableApplicationContext contexto;
    private static Server servidor;
    private static ManagedChannel canal;

    private final AtomicReference<Metadata> cabeceras = new AtomicReference<>();
    private final AtomicReference<Metadata> trailers = new AtomicReference<>();

    /** Aplicacion ensambla la correlación, la seguridad y un servicio que responde vacío; va sin @Configuration para que el escaneo de la aplicación no la recoja */
    @EnableAutoConfiguration
    @Import({ConfiguracionDeSeguridad.class, ConfiguracionDeObservabilidad.class})
    static class Aplicacion {

        /** inventario responde una disponibilidad vacía */
        @Bean
        InventarioServiceGrpc.InventarioServiceImplBase inventario() {
            return new InventarioServiceGrpc.InventarioServiceImplBase() {
                /** obtenerDisponibilidad responde sin asientos */
                @Override
                public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
                        StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
                    respuesta.onNext(ObtenerDisponibilidadResponse.getDefaultInstance());
                    respuesta.onCompleted();
                }
            };
        }
    }

    /** arrancar levanta el emisor, la aplicación y el servidor en proceso */
    @BeforeAll
    static void arrancar() throws IOException {
        emisor = new EmisorDePrueba(LLAVE);
        PropiedadesDeSeguridad propiedades = emisor.propiedades();
        contexto = new SpringApplicationBuilder(Aplicacion.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--ticketera.seguridad.emisor=" + propiedades.emisor(),
                        "--ticketera.seguridad.jwks-uri=" + propiedades.jwksUri(),
                        "--ticketera.seguridad.audiencia=" + propiedades.audiencia(),
                        "--ticketera.seguridad.jwks-tiempo-limite=2s",
                        "--spring.grpc.server.factory.enabled=false",
                        "--spring.main.keep-alive=false",
                        "--spring.grpc.server.health.services.validate-membership=false",
                        "--spring.autoconfigure.exclude="
                                + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration");

        GrpcServiceConfigurer configurador = contexto.getBean(GrpcServiceConfigurer.class);
        String nombre = InProcessServerBuilder.generateName();
        InProcessServerBuilder constructor = InProcessServerBuilder.forName(nombre).directExecutor();
        contexto.getBean(GrpcServiceDiscoverer.class).findServices()
                .forEach(servicio -> constructor.addService(configurador.configure(servicio, null)));
        servidor = constructor.build().start();
        canal = InProcessChannelBuilder.forName(nombre).directExecutor().build();
    }

    /** detener cierra el canal, el servidor, la aplicación y el emisor */
    @AfterAll
    static void detener() {
        canal.shutdownNow();
        servidor.shutdownNow();
        contexto.close();
        emisor.close();
    }

    /** unRechazoDevuelveElIdEnLosTrailersYLoDejaEnElAviso verifica la respuesta, el aviso y la línea de cierre */
    @Test
    void unRechazoDevuelveElIdEnLosTrailersYLoDejaEnElAviso() {
        try (RegistroCapturado registro = new RegistroCapturado("ticketera.plataforma")) {
            StatusRuntimeException falla =
                    assertThrows(StatusRuntimeException.class, () -> listar(con("rechazo-1", null)));

            assertEquals(Status.Code.UNAUTHENTICATED, falla.getStatus().getCode());
            assertEquals("rechazo-1", trailers.get().get(CABECERA));
            ILoggingEvent aviso = registro.eventos(Level.WARN).getFirst();
            assertEquals(InterceptorDeSeguridad.class.getName(), aviso.getLoggerName());
            assertEquals("rechazo-1", aviso.getMDCPropertyMap().get(Correlacion.CLAVE));

            ILoggingEvent cierre = lineaDeCierre(registro);
            Map<String, String> campos = cierre.getKeyValuePairs().stream()
                    .collect(Collectors.toMap(par -> par.key, par -> String.valueOf(par.value)));
            assertEquals("inventario", campos.get("modulo"));
            assertEquals("ticketera.v1.InventarioService/ObtenerDisponibilidad", campos.get("operacion"));
            assertEquals("UNAUTHENTICATED", campos.get("resultado"));
            assertTrue(Long.parseLong(campos.get("duracionMs")) >= 0);
            assertEquals("rechazo-1", cierre.getMDCPropertyMap().get(Correlacion.CLAVE));
        }
    }

    /** niElTokenNiElValorAlteradoQuedanEnElRegistro verifica una llamada aceptada y otra con la firma cambiada */
    @Test
    void niElTokenNiElValorAlteradoQuedanEnElRegistro() {
        String valido = EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos("comprador"));
        String alterado = valido.substring(0, valido.lastIndexOf('.') + 1) + "firmaAlterada";
        try (RegistroCapturado registro = new RegistroCapturado("ticketera.plataforma")) {
            listar(con("token-1", "Bearer " + valido));
            assertThrows(StatusRuntimeException.class, () -> listar(con("token-2", "Bearer " + alterado)));

            assertFalse(registro.todos().isEmpty());
            assertFalse(registro.contiene(valido));
            assertFalse(registro.contiene(alterado));
        }
    }

    /** laCorrelacionCorreAntesQueLaSeguridad verifica los números de orden de los dos interceptores */
    @Test
    void laCorrelacionCorreAntesQueLaSeguridad() {
        assertTrue(InterceptorDeCorrelacion.ORDEN < InterceptorDeSeguridad.ORDEN);
    }

    /** lineaDeCierre exige que el interceptor de correlación haya escrito una sola línea y la devuelve */
    private static ILoggingEvent lineaDeCierre(RegistroCapturado registro) {
        List<ILoggingEvent> lineas = registro.todos().stream()
                .filter(evento -> evento.getLoggerName().equals(InterceptorDeCorrelacion.class.getName()))
                .toList();
        assertEquals(1, lineas.size());
        return lineas.getFirst();
    }

    /** con devuelve el canal que envía las cabeceras indicadas y captura las de la respuesta */
    private Channel con(String id, String autorizacion) {
        Metadata salida = new Metadata();
        salida.put(CABECERA, id);
        if (autorizacion != null) {
            salida.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), autorizacion);
        }
        cabeceras.set(null);
        trailers.set(null);
        return ClientInterceptors.intercept(canal,
                MetadataUtils.newAttachHeadersInterceptor(salida),
                MetadataUtils.newCaptureMetadataInterceptor(cabeceras, trailers));
    }

    /** listar llama a ObtenerDisponibilidad por el canal indicado */
    private static void listar(Channel destino) {
        InventarioServiceGrpc.newBlockingStub(destino).obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance());
    }
}
