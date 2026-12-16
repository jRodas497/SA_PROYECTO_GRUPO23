package ticketera.plataforma.seguridad;

import java.util.Objects;
import java.util.Set;

/** PrincipalAutenticado representa a quien hace la llamada: el identificador sub de su token y sus roles de realm */
public record PrincipalAutenticado(String sub, Set<String> roles) {

    /** PrincipalAutenticado exige un sub no vacío y guarda una copia inmutable de los roles */
    public PrincipalAutenticado {
        Objects.requireNonNull(sub, "sub");
        if (sub.isBlank()) {
            throw new IllegalArgumentException("El sub no puede estar vacío");
        }
        roles = Set.copyOf(roles);
    }
}
