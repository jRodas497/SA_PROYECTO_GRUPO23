package ticketera.plataforma.seguridad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.jwk.RSAKey;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.service.GrpcServiceConfigurer;
import org.springframework.grpc.server.service.GrpcServiceDiscoverer;
import ticketera.v1.InventarioServiceGrpc;
import ticketera.v1.ObtenerDisponibilidadRequest;
import ticketera.v1.ObtenerDisponibilidadResponse;

/** OrdenDeInterceptoresTest comprueba, con el ensamblado de interceptores de la aplicación, que la seguridad corre antes que la lógica de negocio */
class OrdenDeInterceptoresTest {

    /** PASOS anota, en orden, lo que ve cada pieza de negocio que llega a ejecutarse */
    private static final List<String> PASOS = new CopyOnWriteArrayList<>();

    /** LLAVE es la llave publicada por el emisor de prueba */
    private static final RSAKey LLAVE = EmisorDePrueba.llave("vigente");

    private static EmisorDePrueba emisor;

    private static ConfigurableApplicationContext contexto;

    private static Server servidor;

    private static ManagedChannel canal;

    /** Aplicacion ensambla la seguridad real, un servicio y un interceptor de negocio; va sin @Configuration para que el escaneo de la aplicación no la recoja */
    @EnableAutoConfiguration
    @Import(ConfiguracionDeSeguridad.class)
    static class Aplicacion {

        /** inventario anota el principal que ve el servicio */
        @Bean
        InventarioServiceGrpc.InventarioServiceImplBase inventario() {
            return new InventarioServiceGrpc.InventarioServiceImplBase() {
                /** obtenerDisponibilidad anota la llamada y responde vacío */
                @Override
                public void obtenerDisponibilidad(ObtenerDisponibilidadRequest peticion,
                        StreamObserver<ObtenerDisponibilidadResponse> respuesta) {
                    PASOS.add("servicio:" + sujetoActual());
                    respuesta.onNext(ObtenerDisponibilidadResponse.getDefaultInstance());
                    respuesta.onCompleted();
                }
            };
        }

        /** interceptorDeNegocio crea el interceptor que representa la lógica propia de un módulo */
        @Bean
        InterceptorDeNegocio interceptorDeNegocio() {
            return new InterceptorDeNegocio();
        }
    }

    /** InterceptorDeNegocio anota el principal que ya está disponible cuando le toca correr */
    @GlobalServerInterceptor
    @Order(100)
    static class InterceptorDeNegocio implements ServerInterceptor {

        /** interceptCall anota la llamada y la deja seguir */
        @Override
        public <S, R> ServerCall.Listener<S> interceptCall(
                ServerCall<S, R> llamada, Metadata cabeceras, ServerCallHandler<S, R> siguiente) {
            PASOS.add("negocio:" + sujetoActual());
            return siguiente.startCall(llamada, cabeceras);
        }
    }

    /** arrancar levanta el emisor, la aplicación y el servidor en proceso */
    @BeforeAll
    static void arrancar() throws IOException {
        emisor = new EmisorDePrueba(LLAVE);
        contexto = new SpringApplicationBuilder(Aplicacion.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--ticketera.seguridad.emisor=" + EmisorDePrueba.EMISOR,
                        "--ticketera.seguridad.jwks-uri=" + emisor.uri(),
                        "--ticketera.seguridad.audiencia=" + EmisorDePrueba.AUDIENCIA,
                        "--ticketera.seguridad.jwks-tiempo-limite=2s",
                        "--spring.grpc.server.factory.enabled=false",
                        "--spring.main.keep-alive=false",
                        "--spring.main.banner-mode=off",
                        // Sin base de datos no existe el indicador "db" que usa el grupo de salud readiness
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

    /** limpiar vacía las anotaciones antes de cada prueba */
    @BeforeEach
    void limpiar() {
        PASOS.clear();
    }

    /** unaLlamadaRechazadaNoLlegaALaLogicaDeNegocio verifica que ni el interceptor de negocio ni el servicio se ejecutan */
    @Test
    void unaLlamadaRechazadaNoLlegaALaLogicaDeNegocio() {
        StatusRuntimeException sinToken = assertThrows(StatusRuntimeException.class, () -> listar(canal));
        StatusRuntimeException sinPermiso = assertThrows(StatusRuntimeException.class, () -> listar(como()));

        assertEquals(Status.Code.UNAUTHENTICATED, sinToken.getStatus().getCode());
        assertEquals(Status.Code.PERMISSION_DENIED, sinPermiso.getStatus().getCode());
        assertTrue(PASOS.isEmpty(), PASOS::toString);
    }

    /** laLogicaDeNegocioYaVeElPrincipal verifica que, cuando corre, la autenticación ya ocurrió */
    @Test
    void laLogicaDeNegocioYaVeElPrincipal() {
        listar(como("comprador"));

        assertEquals(List.of("negocio:usuario-de-prueba", "servicio:usuario-de-prueba"), PASOS);
    }

    /** sujetoActual devuelve el sub del principal de la llamada en curso, o un aviso de que no hay */
    private static String sujetoActual() {
        return ContextoDeSeguridad.principalActual().map(PrincipalAutenticado::sub).orElse("sin principal");
    }

    /** como devuelve el canal con un token válido de los roles indicados */
    private static Channel como(String... roles) {
        Metadata cabeceras = new Metadata();
        cabeceras.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + EmisorDePrueba.firmar(LLAVE, EmisorDePrueba.reclamos(roles)));
        return ClientInterceptors.intercept(canal, MetadataUtils.newAttachHeadersInterceptor(cabeceras));
    }

    /** listar llama a ObtenerDisponibilidad por el canal indicado */
    private static void listar(Channel destino) {
        InventarioServiceGrpc.newBlockingStub(destino).obtenerDisponibilidad(ObtenerDisponibilidadRequest.getDefaultInstance());
    }
}
