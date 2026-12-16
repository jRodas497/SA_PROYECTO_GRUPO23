package ticketera.plataforma.grpc;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.NettyServerBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** ServidorInterno levanta con grpc-java un segundo servidor, porque spring-grpc configura un solo servidor de red y publica en él todos los servicios */
public class ServidorInterno implements SmartLifecycle {

    /** LOG registra la apertura del puerto y los apagados que no terminan a tiempo */
    private static final Logger LOG = LoggerFactory.getLogger(ServidorInterno.class);

    private final InetSocketAddress direccion;
    private final ServerServiceDefinition servicio;
    private final Duration esperaDeApagado;
    private volatile Server servidor;

    /** ServidorInterno recibe la dirección de escucha, el servicio con sus interceptores y lo que espera al apagarse */
    public ServidorInterno(InetSocketAddress direccion, ServerServiceDefinition servicio, Duration esperaDeApagado) {
        this.direccion = direccion;
        this.servicio = servicio;
        this.esperaDeApagado = esperaDeApagado;
    }

    /** start abre el puerto, y si no puede hace fallar el arranque de la aplicación */
    @Override
    public void start() {
        try {
            servidor = NettyServerBuilder.forAddress(direccion)
                    .addService(servicio)
                    .build()
                    .start();
        } catch (IOException falla) {
            throw new UncheckedIOException("No se pudo abrir el puerto gRPC interno " + direccion.getPort(), falla);
        }
        LOG.info("Servidor gRPC interno escuchando en el puerto {}", servidor.getPort());
    }

    /** stop deja de aceptar llamadas, espera las que están en curso y corta las que superan la espera */
    @Override
    public void stop() {
        Server actual = servidor;
        if (actual == null) {
            return;
        }
        actual.shutdown();
        try {
            if (!actual.awaitTermination(esperaDeApagado.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("El servidor gRPC interno no terminó en {} ms y corta las llamadas en curso",
                        esperaDeApagado.toMillis());
                actual.shutdownNow();
            }
        } catch (InterruptedException interrumpida) {
            actual.shutdownNow();
            Thread.currentThread().interrupt();
        }
        servidor = null;
    }

    /** isRunning indica si el puerto está abierto */
    @Override
    public boolean isRunning() {
        return servidor != null;
    }

    /** puerto devuelve el puerto abierto, útil cuando se configuró el 0 */
    public int puerto() {
        return servidor.getPort();
    }
}
