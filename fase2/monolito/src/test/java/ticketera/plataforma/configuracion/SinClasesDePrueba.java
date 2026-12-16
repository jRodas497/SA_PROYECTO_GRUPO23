package ticketera.plataforma.configuracion;

import java.io.IOException;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

/** SinClasesDePrueba saca del escaneo las configuraciones de las pruebas, para arrancar la aplicación tal como es */
final class SinClasesDePrueba extends TypeExcludeFilter {

    /** en registra el filtro en un contexto antes de que escanee sus paquetes */
    static void en(ConfigurableApplicationContext contexto) {
        contexto.getBeanFactory().registerSingleton("sinClasesDePrueba", new SinClasesDePrueba());
    }

    /** match descarta las clases compiladas en la carpeta de pruebas */
    @Override
    public boolean match(MetadataReader lector, MetadataReaderFactory fabrica) throws IOException {
        return lector.getResource().getURL().getPath().contains("/test-classes/");
    }

    /** equals trata como iguales dos filtros de esta clase */
    @Override
    public boolean equals(Object otro) {
        return otro != null && getClass() == otro.getClass();
    }

    /** hashCode acompaña a equals */
    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
