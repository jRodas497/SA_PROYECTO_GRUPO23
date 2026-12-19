package ticketera.plataforma.grpc;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.LoadBalancerRegistry;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** CanalDeCliente abre un canal gRPC sin TLS para tráfico interno, sin reintentos, y lo cierra en orden al apagar */
public final class CanalDeCliente implements AutoCloseable {

    /** LOG registra los cierres que no terminan a tiempo */
    private static final Logger LOG = LoggerFactory.getLogger(CanalDeCliente.class);

    /** ESPERA_DE_CIERRE es lo que se espera a las llamadas en curso antes de cortarlas */
    private static final Duration ESPERA_DE_CIERRE = Duration.ofSeconds(5);

    /** ENTRE_REINICIOS es el tiempo mínimo en nanosegundos entre dos pedidos de reconexión */
    private static final long ENTRE_REINICIOS = Duration.ofSeconds(1).toNanos();

    private final ManagedChannel canal;
    private final Duration esperaDeCierre;
    private final Channel conReconexion;

    /** CanalDeCliente recibe un canal ya construido y lo que espera al cerrarlo */
    CanalDeCliente(ManagedChannel canal, Duration esperaDeCierre) {
        this.canal = canal;
        this.esperaDeCierre = esperaDeCierre;
        this.conReconexion = ClientInterceptors.intercept(canal, new ReconexionAnteCaida());
    }

    /** hacia recibe el destino, por ejemplo dns:///host:puerto, y la política de balanceo, y devuelve el canal */
    public static CanalDeCliente hacia(String destino, String balanceo) {
        if (LoadBalancerRegistry.getDefaultRegistry().getProvider(balanceo) == null) {
            throw new IllegalArgumentException("Política de balanceo gRPC desconocida: " + balanceo);
        }
        return new CanalDeCliente(abrir(destino, balanceo), ESPERA_DE_CIERRE);
    }

    /** abrir construye el canal de red hacia el destino */
    static ManagedChannel abrir(String destino, String balanceo) {
        return Grpc.newChannelBuilder(destino, InsecureChannelCredentials.create())
                .defaultLoadBalancingPolicy(balanceo)
                .disableRetry()
                .build();
    }

    /** canal devuelve el canal sobre el que se crean los stubs, que acorta la espera de reconexión tras una caída */
    public Channel canal() {
        return conReconexion;
    }

    /** cerrado indica si el canal ya no tiene llamadas en curso ni admite nuevas */
    public boolean cerrado() {
        return canal.isTerminated();
    }

    /** close deja de aceptar llamadas, espera las que están en curso y corta las que superan la espera */
    @Override
    public void close() {
        canal.shutdown();
        try {
            if (!canal.awaitTermination(esperaDeCierre.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("El canal gRPC no terminó en {} ms y corta las llamadas en curso", esperaDeCierre.toMillis());
                canal.shutdownNow().awaitTermination(esperaDeCierre.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException interrumpido) {
            canal.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** ReconexionAnteCaida pide reconectar cuando una llamada termina en UNAVAILABLE, sin cambiar su resultado */
    private final class ReconexionAnteCaida implements ClientInterceptor {

        private final AtomicLong ultimoReinicio = new AtomicLong(System.nanoTime() - ENTRE_REINICIOS);

        /** interceptCall observa el estado con que termina la llamada */
        @Override
        public <S, R> ClientCall<S, R> interceptCall(
                MethodDescriptor<S, R> metodo, CallOptions opciones, Channel siguiente) {
            return new ForwardingClientCall.SimpleForwardingClientCall<>(siguiente.newCall(metodo, opciones)) {
                /** start envuelve al oyente para ver el cierre de la llamada */
                @Override
                public void start(ClientCall.Listener<R> oyente, Metadata cabeceras) {
                    super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(oyente) {
                        /** onClose pide reconectar si no se llegó al servicio y entrega el estado sin tocarlo */
                        @Override
                        public void onClose(Status estado, Metadata finales) {
                            if (estado.getCode() == Status.Code.UNAVAILABLE) {
                                reiniciarSiToca();
                            }
                            super.onClose(estado, finales);
                        }
                    }, cabeceras);
                }
            };
        }

        /** reiniciarSiToca pide a gRPC que no espere más para reconectar, como máximo una vez por segundo */
        private void reiniciarSiToca() {
            long ahora = System.nanoTime();
            long anterior = ultimoReinicio.get();
            if (ahora - anterior >= ENTRE_REINICIOS && ultimoReinicio.compareAndSet(anterior, ahora)) {
                canal.resetConnectBackoff();
            }
        }
    }
}
