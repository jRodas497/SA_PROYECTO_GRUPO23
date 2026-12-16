package ticketera.inventario.aplicacion;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import ticketera.inventario.aplicacion.InicializarAsientos.DatosAsiento;

/** DistribucionDeEventos contiene los eventos, zonas y filas con los que se siembra un inventario nuevo, con los mismos ids que Catálogo */
public final class DistribucionDeEventos {

    /** Zona describe una zona de un lugar con su sección, sus filas y los asientos que tiene cada fila */
    public record Zona(String zonaId, String seccion, int filas, int porFila) {
    }

    /** Lugar describe un recinto y sus zonas */
    public record Lugar(String lugarId, List<Zona> zonas) {
    }

    /** Evento describe una presentación por su id y el lugar donde se realiza */
    public record Evento(String eventoId, Lugar lugar) {

        /** asientos arma todos los asientos del evento, numerando filas y asientos desde 1 */
        public List<DatosAsiento> asientos() {
            List<DatosAsiento> asientos = new ArrayList<>();
            for (Zona zona : lugar.zonas()) {
                for (int fila = 1; fila <= zona.filas(); fila++) {
                    for (int numero = 1; numero <= zona.porFila(); numero++) {
                        String nombreDeFila = String.valueOf(fila);
                        asientos.add(new DatosAsiento(
                                asientoId(lugar.lugarId(), zona.zonaId(), zona.seccion(), nombreDeFila, numero),
                                zona.zonaId(), zona.seccion(), nombreDeFila, numero));
                    }
                }
            }
            return asientos;
        }
    }

    /** ESTADIO_CENTRAL es el lugar de los tres primeros eventos, con 72 asientos */
    private static final Lugar ESTADIO_CENTRAL = new Lugar("cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb", List.of(
            new Zona("b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d", "P", 2, 6),
            new Zona("f1e2ab8e-4a3f-4821-8e59-a8c7c0d1aaa7", "A", 3, 10),
            new Zona("c090b8f3-9ffa-49c1-a14f-b0172a3f3d96", "G", 2, 15)));

    /** ESTADIO_MAYOR es el lugar de la final, con 1,000 asientos */
    private static final Lugar ESTADIO_MAYOR = new Lugar("b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e", List.of(
            new Zona("cf845a3c-a1fc-4388-b6ee-f1381dcbd19e", "P", 10, 10),
            new Zona("e5a6e690-6293-4eaf-a541-2699ade21a24", "A", 15, 20),
            new Zona("15616211-1cc7-4445-81ad-073b0d836b6a", "G", 20, 30)));

    /** EVENTOS son los eventos que se siembran, en orden de fecha */
    public static final List<Evento> EVENTOS = List.of(
            new Evento("28034012-fc1d-45dd-b034-1b324758f0dc", ESTADIO_CENTRAL),
            new Evento("723300cc-f860-46f3-a9d1-5ea9b7984ad2", ESTADIO_CENTRAL),
            new Evento("1c23c8a2-4555-4afe-84c0-bfdba7d0b67f", ESTADIO_CENTRAL),
            new Evento("96c49eac-1aa8-4494-b853-af2c516d5aad", ESTADIO_MAYOR));

    /** DistribucionDeEventos impide crear instancias porque solo expone datos fijos */
    private DistribucionDeEventos() {
    }

    /** asientoId calcula el MD5 de lugar, zona, sección, fila y número y lo escribe como UUID sin cambiar bits, igual que Catálogo */
    static String asientoId(String lugarId, String zonaId, String seccion, String fila, int numero) {
        String ubicacion = String.join("|", lugarId, zonaId, seccion, fila, String.valueOf(numero));
        try {
            ByteBuffer resumen = ByteBuffer.wrap(
                    MessageDigest.getInstance("MD5").digest(ubicacion.getBytes(StandardCharsets.UTF_8)));
            return new UUID(resumen.getLong(), resumen.getLong()).toString();
        } catch (NoSuchAlgorithmException sinMd5) {
            throw new IllegalStateException("La máquina virtual no tiene MD5", sinMd5);
        }
    }
}
