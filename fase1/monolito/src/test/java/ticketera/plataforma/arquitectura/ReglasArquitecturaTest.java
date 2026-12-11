package ticketera.plataforma.arquitectura;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

/** ReglasArquitecturaTest verifica los límites hexagonales de todos los módulos que cuelgan del paquete ticketera */
@AnalyzeClasses(packages = "ticketera", importOptions = ImportOption.DoNotIncludeTests.class)
class ReglasArquitecturaTest {

    /** PAQUETE_COMPOSICION es el único paquete que puede conocer los adaptadores de cualquier módulo */
    private static final String PAQUETE_COMPOSICION = "ticketera.plataforma.configuracion";

    /** DOMINIO_SIN_INFRAESTRUCTURA exige que el dominio no dependa de Spring, JDBC, Kafka, gRPC, Redis, PostgreSQL, Jackson, Avro ni jakarta.persistence */
    @ArchTest
    static final ArchRule DOMINIO_SIN_INFRAESTRUCTURA = noClasses()
            .that().resideInAPackage("..dominio..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..",
                    "java.sql..",
                    "javax.sql..",
                    "org.apache.kafka..",
                    "io.grpc..",
                    "redis.clients..",
                    "io.lettuce..",
                    "org.postgresql..",
                    "com.fasterxml.jackson..",
                    "tools.jackson..",
                    "org.apache.avro..",
                    "jakarta.persistence..")
            .allowEmptyShould(true);

    /** APLICACION_SIN_ADAPTADORES exige que la capa de aplicación no dependa de ningún paquete de adaptadores */
    @ArchTest
    static final ArchRule APLICACION_SIN_ADAPTADORES = noClasses()
            .that().resideInAPackage("..aplicacion..")
            .should().dependOnClassesThat().resideInAPackage("..adaptador..")
            .allowEmptyShould(true);

    /** SIN_ADAPTADORES_AJENOS exige que ningún módulo dependa de los adaptadores de otro, salvo la composición */
    @ArchTest
    static final ArchRule SIN_ADAPTADORES_AJENOS = classes()
            .that().resideInAPackage("ticketera..")
            .and().resideOutsideOfPackage(PAQUETE_COMPOSICION + "..")
            .should(noDependerDeAdaptadoresAjenos())
            .allowEmptyShould(true);

    /** noDependerDeAdaptadoresAjenos crea la condición que marca cada dependencia hacia el adaptador de otro módulo */
    private static ArchCondition<JavaClass> noDependerDeAdaptadoresAjenos() {
        return new ArchCondition<>("no depender de adaptadores de otros módulos") {
            /** check recorre las dependencias de la clase y registra una violación por cada adaptador de otro módulo */
            @Override
            public void check(JavaClass origen, ConditionEvents eventos) {
                String moduloOrigen = modulo(origen.getPackageName());
                for (Dependency dependencia : origen.getDirectDependenciesFromSelf()) {
                    JavaClass destino = dependencia.getTargetClass();
                    String moduloDestino = modulo(destino.getPackageName());
                    if (esAdaptador(destino.getPackageName())
                            && moduloDestino != null
                            && !moduloDestino.equals(moduloOrigen)) {
                        eventos.add(SimpleConditionEvent.violated(origen, dependencia.getDescription()));
                    }
                }
            }
        };
    }

    /** modulo devuelve el segmento que sigue a ticketera en el paquete, o null si el paquete no cuelga de ticketera */
    private static String modulo(String paquete) {
        String[] segmentos = paquete.split("\\.");
        if (segmentos.length >= 2 && segmentos[0].equals("ticketera")) {
            return segmentos[1];
        }
        return null;
    }

    /** esAdaptador indica si el paquete tiene la forma ticketera.módulo.adaptador y sus subpaquetes */
    private static boolean esAdaptador(String paquete) {
        String[] segmentos = paquete.split("\\.");
        return segmentos.length >= 3 && segmentos[0].equals("ticketera") && segmentos[2].equals("adaptador");
    }
}
