package ticketera.plataforma.eventos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** ConversorDeEventosTest convierte con los esquemas reales un contenido de ejemplo por cada evento */
class ConversorDeEventosTest {

    /** ESQUEMAS son los seis esquemas tal como quedan empaquetados */
    private static final EsquemasDeEventos ESQUEMAS = new EsquemasDeEventos();

    /** CONVERSOR es la pieza que se prueba */
    private static final ConversorDeEventos CONVERSOR = new ConversorDeEventos(ESQUEMAS);

    /** COMUNES son los campos que llevan todos los eventos, con la hora en milisegundos */
    private static final String COMUNES = """
            "eventId": "11111111-1111-1111-1111-111111111111", "occurredAt": 1800000000123,
            "reservaId": "22222222-2222-2222-2222-222222222222"
            """;

    /** ORDEN es el id de orden de los ejemplos */
    private static final String ORDEN = "\"ordenId\": \"33333333-3333-3333-3333-333333333333\"";

    /** ASIENTO son los campos de evento, asiento y comprador de los ejemplos */
    private static final String ASIENTO = """
            "eventoId": "evento-1", "asientoId": "asiento-1", "compradorId": "comprador-1"
            """;

    /** ejemplos arma el contenido de cada evento tal como lo escribe una Outbox */
    static Stream<Arguments> ejemplos() {
        return Stream.of(
                Arguments.of("ReservaCreada", "reserva-creada",
                        objeto(COMUNES, ASIENTO, "\"zonaId\": \"zona-1\", \"expiresAt\": 1800000600123")),
                Arguments.of("ReservaExpirada", "reserva-expirada", objeto(COMUNES, ASIENTO)),
                Arguments.of("OrdenCreada", "orden-creada",
                        objeto(COMUNES, ORDEN, ASIENTO, "\"montoCentavos\": 80000, \"moneda\": \"GTQ\"")),
                Arguments.of("PagoAprobado", "pago-aprobado",
                        objeto(COMUNES, ORDEN, "\"pagoId\": \"p-1\", \"montoCentavos\": 80000, \"moneda\": \"GTQ\"")),
                Arguments.of("PagoRechazado", "pago-rechazado",
                        objeto(COMUNES, ORDEN, "\"pagoId\": \"p-1\", \"motivo\": \"FONDOS_INSUFICIENTES\"")),
                Arguments.of("BoletoEmitido", "boleto-emitido",
                        objeto(COMUNES, ORDEN, "\"boletoId\": \"b-1\"", ASIENTO)));
    }

    /** cadaEventoSeConvierteEnUnRegistroValido verifica el nombre, los campos comunes y la validez contra el esquema */
    @ParameterizedTest
    @MethodSource("ejemplos")
    void cadaEventoSeConvierteEnUnRegistroValido(String tipo, String topico, String contenido) {
        GenericRecord registro = CONVERSOR.convertir(tipo, topico, contenido);

        assertEquals("ticketera.eventos.v1." + tipo, registro.getSchema().getFullName());
        assertEquals(1_800_000_000_123L, registro.get("occurredAt"));
        assertEquals("22222222-2222-2222-2222-222222222222", registro.get("reservaId"));
        assertTrue(GenericData.get().validate(registro.getSchema(), registro));
    }

    /** elEnumSeEntregaComoSimboloAvro verifica el tipo que espera el serializador para el motivo */
    @Test
    void elEnumSeEntregaComoSimboloAvro() {
        GenericRecord registro = CONVERSOR.convertir("PagoRechazado", "pago-rechazado",
                objeto(COMUNES, ORDEN, "\"pagoId\": \"p-1\", \"motivo\": \"TARJETA_RECHAZADA\""));

        assertEquals(GenericData.EnumSymbol.class, registro.get("motivo").getClass());
        assertEquals("TARJETA_RECHAZADA", registro.get("motivo").toString());
    }

    /** unCampoDeMasSeIgnora verifica que el registro solo lleva lo que declara el esquema */
    @Test
    void unCampoDeMasSeIgnora() {
        GenericRecord registro = CONVERSOR.convertir("ReservaExpirada", "reserva-expirada",
                objeto(COMUNES, ASIENTO, "\"codigoQr\": \"no-debe-viajar\""));

        assertTrue(registro.getSchema().getField("codigoQr") == null);
        assertEquals("evento-1", registro.get("eventoId"));
    }

    /** unCampoAusenteONuloEsUnError verifica que el mensaje nombra el campo que falta */
    @Test
    void unCampoAusenteONuloEsUnError() {
        assertFalla("ReservaExpirada", "reserva-expirada",
                objeto(COMUNES, "\"eventoId\": \"e\", \"asientoId\": \"a\""), "Falta el campo compradorId");
        assertFalla("ReservaExpirada", "reserva-expirada",
                objeto(COMUNES, "\"eventoId\": null, \"asientoId\": \"a\", \"compradorId\": \"c\""),
                "Falta el campo eventoId");
    }

    /** unTipoIncorrectoEsUnError verifica que no se convierte entre texto, enteros y decimales */
    @Test
    void unTipoIncorrectoEsUnError() {
        Map<String, String> casos = new LinkedHashMap<>();
        casos.put("\"montoCentavos\": \"80000\", \"moneda\": \"GTQ\"", "montoCentavos");
        casos.put("\"montoCentavos\": 800.5, \"moneda\": \"GTQ\"", "montoCentavos");
        casos.put("\"montoCentavos\": 99999999999999999999, \"moneda\": \"GTQ\"", "montoCentavos");
        casos.put("\"montoCentavos\": 80000, \"moneda\": 320", "moneda");

        casos.forEach((campos, nombre) -> assertFalla("PagoAprobado", "pago-aprobado",
                objeto(COMUNES, ORDEN, "\"pagoId\": \"p-1\"", campos), "El campo " + nombre + " debe ser"));
    }

    /** unSimboloDesconocidoEsUnError verifica que el enum no cae en el valor por defecto */
    @Test
    void unSimboloDesconocidoEsUnError() {
        assertFalla("PagoRechazado", "pago-rechazado",
                objeto(COMUNES, ORDEN, "\"pagoId\": \"p-1\", \"motivo\": \"SIN_SALDO\""), "El campo motivo debe ser");
    }

    /** unTipoUnTopicoOUnContenidoInvalidosSonErrores verifica las filas que no se pueden relacionar con un esquema */
    @Test
    void unTipoUnTopicoOUnContenidoInvalidosSonErrores() {
        assertFalla("OtroEvento", "boleto-emitido", "{}", "Tipo de evento desconocido");
        assertFalla("BoletoEmitido", "reserva-creada", "{}", "no corresponde");
        assertFalla("BoletoEmitido", "otro-topico", "{}", "no corresponde");
        assertFalla("BoletoEmitido", "boleto-emitido", "[1, 2]", "no es un objeto JSON");
        assertFalla("BoletoEmitido", "boleto-emitido", "{roto", "no es JSON válido");
    }

    /** objeto une grupos de campos en un objeto JSON */
    private static String objeto(String... grupos) {
        return "{" + String.join(",", grupos) + "}";
    }

    /** assertFalla comprueba que la conversión falla y que el mensaje explica por qué */
    private static void assertFalla(String tipo, String topico, String contenido, String parte) {
        ErrorDeConversion falla = assertThrows(ErrorDeConversion.class,
                () -> CONVERSOR.convertir(tipo, topico, contenido));
        assertTrue(falla.getMessage().contains(parte), falla.getMessage());
    }
}
