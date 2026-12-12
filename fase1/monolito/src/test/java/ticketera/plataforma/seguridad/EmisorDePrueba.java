package ticketera.plataforma.seguridad;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** EmisorDePrueba firma tokens con llaves generadas en memoria y publica su JWKS en un servidor HTTP local cuyas llaves se pueden reemplazar */
public final class EmisorDePrueba implements AutoCloseable {

    /** EMISOR es el iss de los tokens de prueba */
    static final String EMISOR = "http://emisor.prueba/realms/ticketera";

    /** AUDIENCIA es la audiencia que exige el validador de prueba */
    static final String AUDIENCIA = "ticketera-monolito";

    private final HttpServer servidor;
    private final AtomicInteger descargas = new AtomicInteger();
    private volatile String jwks;
    private volatile int estado = 200;

    /** EmisorDePrueba arranca el servidor en un puerto libre y publica las llaves recibidas */
    public EmisorDePrueba(RSAKey... llaves) {
        try {
            servidor = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException falla) {
            throw new UncheckedIOException(falla);
        }
        publicar(llaves);
        servidor.createContext("/certs", intercambio -> {
            descargas.incrementAndGet();
            byte[] cuerpo = jwks.getBytes(StandardCharsets.UTF_8);
            intercambio.getResponseHeaders().add("Content-Type", "application/json");
            intercambio.sendResponseHeaders(estado, cuerpo.length);
            try (OutputStream salida = intercambio.getResponseBody()) {
                salida.write(cuerpo);
            }
        });
        servidor.start();
    }

    /** llave genera un par RSA de 2048 bits con el kid indicado */
    public static RSAKey llave(String kid) {
        try {
            return new RSAKeyGenerator(2048).keyID(kid).generate();
        } catch (JOSEException falla) {
            throw new IllegalStateException(falla);
        }
    }

    /** reclamos devuelve los claims de un token válido por cinco minutos con los roles indicados, listos para modificar */
    public static Map<String, Object> reclamos(String... roles) {
        Instant ahora = Instant.now();
        Map<String, Object> reclamos = new HashMap<>();
        reclamos.put("iss", EMISOR);
        reclamos.put("aud", AUDIENCIA);
        reclamos.put("sub", "usuario-de-prueba");
        reclamos.put("iat", ahora.getEpochSecond());
        reclamos.put("exp", ahora.plus(Duration.ofMinutes(5)).getEpochSecond());
        reclamos.put("realm_access", Map.of("roles", List.of(roles)));
        return reclamos;
    }

    /** firmar devuelve un token compacto RS256 con los claims y el kid de la llave */
    public static String firmar(RSAKey llave, Map<String, Object> reclamos) {
        try {
            JWSObject token = new JWSObject(
                    new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(llave.getKeyID()).build(),
                    new Payload(reclamos));
            token.sign(new RSASSASigner(llave));
            return token.serialize();
        } catch (JOSEException falla) {
            throw new IllegalStateException(falla);
        }
    }

    /** publicar reemplaza las llaves públicas que entrega el servidor */
    void publicar(RSAKey... llaves) {
        jwks = new JWKSet(List.<JWK>of(llaves)).toPublicJWKSet().toString();
    }

    /** responder cambia el código HTTP de las siguientes descargas */
    void responder(int codigo) {
        estado = codigo;
    }

    /** descargas devuelve cuántas veces se ha pedido el JWKS */
    int descargas() {
        return descargas.get();
    }

    /** uri devuelve la dirección local del JWKS */
    String uri() {
        return "http://127.0.0.1:" + servidor.getAddress().getPort() + "/certs";
    }

    /** propiedades devuelve la configuración de seguridad que apunta a este emisor */
    public PropiedadesDeSeguridad propiedades() {
        return new PropiedadesDeSeguridad(EMISOR, uri(), AUDIENCIA, Duration.ofSeconds(2));
    }

    /** close detiene el servidor */
    @Override
    public void close() {
        servidor.stop(0);
    }
}
