package ticketera.plataforma.seguridad;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.PlainHeader;
import com.nimbusds.jose.PlainObject;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.RSAKey;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import ticketera.plataforma.seguridad.TokenInvalidoException.Categoria;

/** ValidadorDeTokenTest comprueba la validación de tokens y la recarga de llaves contra un JWKS local */
class ValidadorDeTokenTest {

    /** VIGENTE es la llave publicada al empezar cada prueba */
    private static final RSAKey VIGENTE = EmisorDePrueba.llave("vigente");

    /** NUEVA es la llave que sustituye o acompaña a la vigente en las rotaciones */
    private static final RSAKey NUEVA = EmisorDePrueba.llave("nueva");

    private EmisorDePrueba emisor;
    private ValidadorDeToken validador;

    /** arrancar levanta un emisor con la llave vigente y un validador sin llaves en caché */
    @BeforeEach
    void arrancar() {
        emisor = new EmisorDePrueba(VIGENTE);
        validador = new ValidadorDeToken(emisor.propiedades());
    }

    /** detener apaga el emisor de la prueba */
    @AfterEach
    void detener() {
        emisor.close();
    }

    /** formasDeAudiencia enumera el claim aud como texto, como lista de un elemento y como lista de varios */
    static Stream<Arguments> formasDeAudiencia() {
        return Stream.of(
                Arguments.of(EmisorDePrueba.AUDIENCIA),
                Arguments.of(List.of(EmisorDePrueba.AUDIENCIA)),
                Arguments.of(List.of("account", EmisorDePrueba.AUDIENCIA)));
    }

    /** aceptaLaAudienciaComoTextoOComoLista verifica que ambas formas del claim aud devuelven el principal */
    @ParameterizedTest
    @MethodSource("formasDeAudiencia")
    void aceptaLaAudienciaComoTextoOComoLista(Object audiencia) {
        PrincipalAutenticado principal = validador.validar(token(reclamos -> reclamos.put("aud", audiencia)));

        assertEquals("usuario-de-prueba", principal.sub());
        assertEquals(Set.of("comprador"), principal.roles());
    }

    /** reclamosRechazados enumera cada alteración de los claims con la categoría que debe producir */
    static Stream<Arguments> reclamosRechazados() {
        return Stream.of(
                caso("otro emisor", Categoria.EMISOR, r -> r.put("iss", EmisorDePrueba.EMISOR + "/")),
                caso("sin emisor", Categoria.EMISOR, r -> r.remove("iss")),
                caso("otra audiencia como texto", Categoria.AUDIENCIA, r -> r.put("aud", "otro-servicio")),
                caso("lista sin la audiencia", Categoria.AUDIENCIA, r -> r.put("aud", List.of("account", "otro"))),
                caso("sin audiencia", Categoria.AUDIENCIA, r -> r.remove("aud")),
                caso("vencido por más de 60 s", Categoria.VENCIDO, r -> vigencia(r, -400, -90)),
                caso("todavía no vigente", Categoria.VENCIDO, r -> r.put("nbf", ahora(90))),
                caso("sin exp", Categoria.MALFORMADO, r -> r.remove("exp")),
                caso("sin sub", Categoria.MALFORMADO, r -> r.remove("sub")));
    }

    /** rechazaLosClaimsInvalidos verifica la categoría de cada token bien firmado con claims que no se aceptan */
    @ParameterizedTest(name = "{0}")
    @MethodSource("reclamosRechazados")
    void rechazaLosClaimsInvalidos(String nombre, Categoria categoria, Consumer<Map<String, Object>> alteracion) {
        assertEquals(categoria, rechazo(token(alteracion)).categoria());
    }

    /** toleraUnVencimientoDentroDelDesfase verifica que un token vencido hace menos de 60 s todavía se acepta */
    @Test
    void toleraUnVencimientoDentroDelDesfase() {
        PrincipalAutenticado principal = validador.validar(token(r -> vigencia(r, -400, -30)));

        assertEquals("usuario-de-prueba", principal.sub());
    }

    /** sinRealmAccessEntregaUnPrincipalSinRoles verifica que un token válido sin el claim de roles no obtiene ninguno */
    @Test
    void sinRealmAccessEntregaUnPrincipalSinRoles() {
        PrincipalAutenticado principal = validador.validar(token(r -> r.remove("realm_access")));

        assertEquals(Set.of(), principal.roles());
    }

    /** unRealmAccessConOtraFormaNoDaRoles verifica que un claim de roles mal armado no concede ninguno */
    @Test
    void unRealmAccessConOtraFormaNoDaRoles() {
        PrincipalAutenticado principal = validador.validar(
                token(r -> r.put("realm_access", Map.of("roles", "administrador"))));

        assertEquals(Set.of(), principal.roles());
    }

    /** rechazaLaFirmaDeOtraLlaveConElMismoKid verifica que no basta con declarar el kid publicado */
    @Test
    void rechazaLaFirmaDeOtraLlaveConElMismoKid() {
        RSAKey impostora = EmisorDePrueba.llave(VIGENTE.getKeyID());

        assertEquals(Categoria.FIRMA,
                rechazo(EmisorDePrueba.firmar(impostora, EmisorDePrueba.reclamos("comprador"))).categoria());
    }

    /** rechazaUnaLlaveNoPublicada verifica que una llave ausente del JWKS no sirve */
    @Test
    void rechazaUnaLlaveNoPublicada() {
        assertEquals(Categoria.FIRMA,
                rechazo(EmisorDePrueba.firmar(NUEVA, EmisorDePrueba.reclamos("comprador"))).categoria());
    }

    /** rechazaUnTokenSinFirma verifica que el algoritmo none no se acepta */
    @Test
    void rechazaUnTokenSinFirma() {
        String sinFirma = new PlainObject(new PlainHeader(), new Payload(EmisorDePrueba.reclamos("administrador")))
                .serialize();

        assertEquals(Categoria.MALFORMADO, rechazo(sinFirma).categoria());
        assertEquals(0, emisor.descargas());
    }

    /** rechazaHs256FirmadoConLaLlavePublica verifica que la llave publicada no sirve como secreto simétrico */
    @Test
    void rechazaHs256FirmadoConLaLlavePublica() throws JOSEException {
        JWSObject token = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(VIGENTE.getKeyID()).build(),
                new Payload(EmisorDePrueba.reclamos("administrador")));
        token.sign(new MACSigner(VIGENTE.toRSAPublicKey().getEncoded()));

        assertEquals(Categoria.FIRMA, rechazo(token.serialize()).categoria());
    }

    /** rechazaLoQueNoEsUnJwt verifica que los textos vacíos o sin forma de token son malformados */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "abc", "abc.def", "a.b.c"})
    void rechazaLoQueNoEsUnJwt(String texto) {
        assertEquals(Categoria.MALFORMADO, rechazo(texto).categoria());
    }

    /** laExcepcionNoLlevaElTokenNiCausa verifica que el rechazo no arrastra texto del token */
    @Test
    void laExcepcionNoLlevaElTokenNiCausa() {
        String token = token(r -> r.put("iss", "otro"));

        TokenInvalidoException falla = rechazo(token);

        assertNull(falla.getCause());
        assertEquals(Categoria.EMISOR.motivo(), falla.getMessage());
    }

    /** pideLasLlavesAlPrimerUsoYLasConserva verifica que crear el validador no descarga nada y que la segunda validación usa la caché */
    @Test
    void pideLasLlavesAlPrimerUsoYLasConserva() {
        assertEquals(0, emisor.descargas());

        validador.validar(token(r -> { }));
        validador.validar(token(r -> { }));

        assertEquals(1, emisor.descargas());
    }

    /** informaElJwksInalcanzableConSuDireccion verifica la categoría y el registro ERROR con la URI y sin el token cuando no hay servidor */
    @Test
    void informaElJwksInalcanzableConSuDireccion() {
        String token = token(r -> { });
        emisor.close();

        try (RegistroCapturado registro = new RegistroCapturado()) {
            assertEquals(Categoria.JWKS_INALCANZABLE, rechazo(token).categoria());

            List<ILoggingEvent> errores = registro.eventos(Level.ERROR);
            assertEquals(1, errores.size());
            String mensaje = errores.getFirst().getFormattedMessage();
            assertTrue(mensaje.contains("no se pudo obtener el JWKS de " + emisor.uri()), mensaje);
            assertFalse(registro.contiene(token));
        }
    }

    /** trataUnErrorDelEmisorComoJwksInalcanzable verifica que una respuesta 500 no se confunde con una firma mala */
    @Test
    void trataUnErrorDelEmisorComoJwksInalcanzable() {
        emisor.responder(500);

        assertEquals(Categoria.JWKS_INALCANZABLE, rechazo(token(r -> { })).categoria());
    }

    /** cortaLaDescargaQueNoResponde verifica que el límite configurado evita una espera indefinida */
    @Test
    void cortaLaDescargaQueNoResponde() throws IOException {
        try (ServerSocket mudo = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            ValidadorDeToken lento = new ValidadorDeToken(new PropiedadesDeSeguridad(EmisorDePrueba.EMISOR,
                    "http://127.0.0.1:" + mudo.getLocalPort() + "/certs", EmisorDePrueba.AUDIENCIA,
                    Duration.ofMillis(200)));
            String token = token(r -> { });

            TokenInvalidoException falla = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(TokenInvalidoException.class, () -> lento.validar(token)));

            assertEquals(Categoria.JWKS_INALCANZABLE, falla.categoria());
        }
    }

    /** aceptaDeInmediatoUnKidNuevoTrasReemplazarElJwks verifica que un kid desconocido provoca una recarga sin esperar a que venza la caché */
    @Test
    void aceptaDeInmediatoUnKidNuevoTrasReemplazarElJwks() {
        validador.validar(token(r -> { }));
        emisor.publicar(NUEVA);

        validador.validar(EmisorDePrueba.firmar(NUEVA, EmisorDePrueba.reclamos("comprador")));

        assertEquals(2, emisor.descargas());
    }

    /** sigueAceptandoLaLlaveRetiradaMientrasNoSeRecargue verifica que, con las llaves en caché, retirar una del JWKS no tiene efecto todavía */
    @Test
    void sigueAceptandoLaLlaveRetiradaMientrasNoSeRecargue() {
        String anterior = token(r -> { });
        validador.validar(anterior);
        emisor.publicar(NUEVA);

        validador.validar(anterior);

        assertEquals(1, emisor.descargas());
    }

    /** rechazaLaLlaveRetiradaDespuesDeLaRecarga verifica que, tras recargar por un kid nuevo, la llave anterior deja de servir */
    @Test
    void rechazaLaLlaveRetiradaDespuesDeLaRecarga() {
        String anterior = token(r -> { });
        validador.validar(anterior);
        emisor.publicar(NUEVA);
        validador.validar(EmisorDePrueba.firmar(NUEVA, EmisorDePrueba.reclamos("comprador")));

        assertEquals(Categoria.FIRMA, rechazo(anterior).categoria());
        assertEquals(3, emisor.descargas());
    }

    /** aceptaAmbasLlavesMientrasLasDosEstenPublicadas verifica la rotación en la que la llave anterior se conserva en el JWKS */
    @Test
    void aceptaAmbasLlavesMientrasLasDosEstenPublicadas() {
        String anterior = token(r -> { });
        validador.validar(anterior);
        emisor.publicar(VIGENTE, NUEVA);

        validador.validar(EmisorDePrueba.firmar(NUEVA, EmisorDePrueba.reclamos("comprador")));
        validador.validar(anterior);

        assertEquals(2, emisor.descargas());
    }

    /** descargaElJwksPorCadaKidDesconocido documenta que la recarga no tiene límite de frecuencia */
    @Test
    void descargaElJwksPorCadaKidDesconocido() {
        validador.validar(token(r -> { }));
        String desconocido = EmisorDePrueba.firmar(NUEVA, EmisorDePrueba.reclamos("comprador"));

        rechazo(desconocido);
        rechazo(desconocido);
        rechazo(desconocido);

        assertEquals(4, emisor.descargas());
    }

    /** caso arma los argumentos de un rechazo con su nombre, su categoría y la alteración de los claims */
    private static Arguments caso(String nombre, Categoria categoria, Consumer<Map<String, Object>> alteracion) {
        return Arguments.of(nombre, categoria, alteracion);
    }

    /** ahora devuelve el instante actual desplazado en los segundos indicados, en segundos desde la época */
    private static long ahora(int desplazamiento) {
        return Instant.now().plusSeconds(desplazamiento).getEpochSecond();
    }

    /** vigencia fija iat y exp relativos al momento actual */
    private static void vigencia(Map<String, Object> reclamos, int emitido, int vence) {
        reclamos.put("iat", ahora(emitido));
        reclamos.put("exp", ahora(vence));
    }

    /** token firma con la llave vigente un token de comprador con la alteración indicada */
    private static String token(Consumer<Map<String, Object>> alteracion) {
        Map<String, Object> reclamos = EmisorDePrueba.reclamos("comprador");
        alteracion.accept(reclamos);
        return EmisorDePrueba.firmar(VIGENTE, reclamos);
    }

    /** rechazo valida un token que debe fallar y devuelve la excepción */
    private TokenInvalidoException rechazo(String token) {
        return assertThrows(TokenInvalidoException.class, () -> validador.validar(token));
    }
}
