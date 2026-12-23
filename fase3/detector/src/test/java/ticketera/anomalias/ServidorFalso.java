package ticketera.anomalias;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/** Servidor HTTP de prueba: contesta lo que diga una función de «MÉTODO ruta» y cuerpo, y recuerda lo que recibió. */
public final class ServidorFalso implements AutoCloseable {

    public record Respuesta(int estado, String cuerpo) {
    }

    public final List<String> recibidas = new ArrayList<>();
    private final HttpServer servidor;

    public ServidorFalso(BiFunction<String, String, Respuesta> contestar) throws IOException {
        servidor = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        servidor.createContext("/", intercambio -> {
            String cuerpo = new String(intercambio.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String linea = intercambio.getRequestMethod() + " " + intercambio.getRequestURI();
            synchronized (recibidas) {
                recibidas.add(linea + "\n" + cuerpo);
            }
            Respuesta r = contestar.apply(linea, cuerpo);
            byte[] bytes = r.cuerpo().getBytes(StandardCharsets.UTF_8);
            intercambio.sendResponseHeaders(r.estado(), bytes.length == 0 ? -1 : bytes.length);
            intercambio.getResponseBody().write(bytes);
            intercambio.close();
        });
        servidor.start();
    }

    public String url() {
        return "http://127.0.0.1:" + servidor.getAddress().getPort();
    }

    @Override
    public void close() {
        servidor.stop(0);
    }
}
