package ticketera.plataforma.configuracion;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** ModoDeMigracionSinBaseTest comprueba cómo se pide el modo y que falla con código 1 si no puede migrar */
class ModoDeMigracionSinBaseTest {

    /** soloElArgumentoMigrarPideEsteModo verifica la detección entre los argumentos */
    @Test
    void soloElArgumentoMigrarPideEsteModo() {
        assertThat(ModoDeMigracion.pedido(new String[] {"--spring.main.banner-mode=off", "migrar"})).isTrue();
        assertThat(ModoDeMigracion.pedido(new String[] {"--migrar=false", "Migrar"})).isFalse();
        assertThat(ModoDeMigracion.pedido(new String[0])).isFalse();
    }

    /** sinBaseTerminaConCodigoUno verifica que el Job se entera de que no migró */
    @Test
    void sinBaseTerminaConCodigoUno() {
        assertThat(ModoDeMigracion.ejecutar(new String[] {"--POSTGRES_HOST=127.0.0.1", "--POSTGRES_PUERTO=1",
                "--POSTGRES_BASE=valor", "--POSTGRES_USUARIO=valor", "--POSTGRES_CONTRASENA=valor"})).isEqualTo(1);
    }

    /** sinLasVariablesDeLaBaseTerminaConCodigoUno verifica la misma validación que en el arranque normal */
    @Test
    void sinLasVariablesDeLaBaseTerminaConCodigoUno() {
        assertThat(ModoDeMigracion.ejecutar(new String[] {"--POSTGRES_BASE=", "--POSTGRES_USUARIO=",
                "--POSTGRES_CONTRASENA="})).isEqualTo(1);
    }
}
