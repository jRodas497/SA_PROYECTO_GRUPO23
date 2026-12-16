package ticketera.plataforma.seguridad;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.proc.BadJOSEException;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestOperations;
import org.springframework.web.client.RestTemplate;
import ticketera.plataforma.seguridad.TokenInvalidoException.Categoria;

/** ValidadorDeToken verifica firma RS256, emisor, audiencia y vigencia de un token y obtiene su principal; las llaves se piden al primer uso */
public class ValidadorDeToken {

    /** LOG registra cada rechazo con su categoría y motivo, nunca con el token */
    private static final Logger LOG = LoggerFactory.getLogger(ValidadorDeToken.class);

    private final NimbusJwtDecoder decodificador;
    private final String jwksUri;

    /** ValidadorDeToken arma el decodificador y sus validaciones a partir de las propiedades, sin hacer llamadas de red */
    public ValidadorDeToken(PropiedadesDeSeguridad propiedades) {
        this.jwksUri = propiedades.jwksUri();
        this.decodificador = NimbusJwtDecoder.withJwkSetUri(jwksUri)
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .restOperations(clienteHttp(propiedades.jwksTiempoLimite()))
                .build();
        this.decodificador.setJwtValidator(validaciones(propiedades.emisor(), propiedades.audiencia()));
    }

    /** validar recibe un token compacto y devuelve su principal, o lanza TokenInvalidoException si no se puede aceptar */
    public PrincipalAutenticado validar(String token) {
        if (token == null || token.isBlank()) {
            throw rechazar(Categoria.MALFORMADO);
        }
        try {
            return principalDe(decodificador.decode(token));
        } catch (JwtValidationException falla) {
            throw rechazar(Categoria.valueOf(falla.getErrors().iterator().next().getErrorCode()));
        } catch (JwtException falla) {
            throw clasificar(falla);
        }
    }

    /** clasificar recorre las causas de una falla de decodificación y devuelve la excepción de la categoría que corresponde */
    private TokenInvalidoException clasificar(JwtException falla) {
        Throwable raiz = falla;
        boolean sinLlaves = false;
        boolean sinFirmaValida = false;
        for (Throwable causa = falla; causa != null; causa = causa.getCause()) {
            sinLlaves |= causa instanceof KeySourceException;
            sinFirmaValida |= causa instanceof BadJOSEException;
            raiz = causa;
        }
        if (sinLlaves) {
            LOG.error("Token rechazado [{}]: no se pudo obtener el JWKS de {} (causa: {})",
                    Categoria.JWKS_INALCANZABLE, jwksUri, raiz.getClass().getSimpleName());
            return new TokenInvalidoException(Categoria.JWKS_INALCANZABLE);
        }
        return rechazar(sinFirmaValida ? Categoria.FIRMA : Categoria.MALFORMADO);
    }

    /** rechazar registra la categoría y el motivo de un token no aceptado y devuelve la excepción correspondiente */
    private static TokenInvalidoException rechazar(Categoria categoria) {
        LOG.debug("Token rechazado [{}]: {}", categoria, categoria.motivo());
        return new TokenInvalidoException(categoria);
    }

    /** principalDe convierte un token ya validado en el principal, con el sub obligatorio y los roles de realm_access */
    private static PrincipalAutenticado principalDe(Jwt jwt) {
        String sub = jwt.getSubject();
        if (sub == null || sub.isBlank()) {
            throw rechazar(Categoria.MALFORMADO);
        }
        return new PrincipalAutenticado(sub, rolesDe(jwt));
    }

    /** rolesDe devuelve los textos de realm_access.roles, o un conjunto vacío si el claim no está o tiene otra forma */
    private static Set<String> rolesDe(Jwt jwt) {
        Object acceso = jwt.getClaim("realm_access");
        if (acceso instanceof Map<?, ?> mapa && mapa.get("roles") instanceof Collection<?> roles) {
            return roles.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .collect(Collectors.toUnmodifiableSet());
        }
        return Set.of();
    }

    /** validaciones combina emisor exacto, audiencia contenida en aud, exp presente y vigencia con el desfase estándar de 60 segundos */
    private static OAuth2TokenValidator<Jwt> validaciones(String emisor, String audiencia) {
        JwtTimestampValidator vigencia = new JwtTimestampValidator();
        return new DelegatingOAuth2TokenValidator<>(
                exigir(jwt -> emisor.equals(jwt.getClaimAsString("iss")), Categoria.EMISOR),
                exigir(jwt -> jwt.getAudience() != null && jwt.getAudience().contains(audiencia), Categoria.AUDIENCIA),
                exigir(jwt -> jwt.getExpiresAt() != null, Categoria.MALFORMADO),
                exigir(jwt -> !vigencia.validate(jwt).hasErrors(), Categoria.VENCIDO));
    }

    /** exigir crea una validación que falla con la categoría indicada cuando el token no cumple la condición */
    private static OAuth2TokenValidator<Jwt> exigir(Predicate<Jwt> condicion, Categoria categoria) {
        return jwt -> condicion.test(jwt)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error(categoria.name()));
    }

    /** clienteHttp crea el cliente de la descarga del JWKS con el mismo límite para conectar y para leer */
    @SuppressWarnings("removal")
    private static RestOperations clienteHttp(Duration limite) {
        SimpleClientHttpRequestFactory fabrica = new SimpleClientHttpRequestFactory();
        fabrica.setConnectTimeout(limite);
        fabrica.setReadTimeout(limite);
        return new RestTemplate(fabrica);
    }
}
