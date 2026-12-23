package ticketera.notificaciones.aplicacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ticketera.notificaciones.aplicacion.ValidarBoleto.Decision;
import ticketera.notificaciones.aplicacion.ValidarBoleto.Escaneo;
import ticketera.notificaciones.aplicacion.puertos.RegistroDeEntradas;
import ticketera.notificaciones.dominio.Boleto;
import ticketera.notificaciones.dominio.ErrorNotificaciones;
import ticketera.notificaciones.dominio.UsoDeBoleto;

/** Reglas de la entrada con dobles en memoria; la carrera entre escaneos se prueba contra PostgreSQL en el monolito */
class ValidarBoletoTest {

    private static final Instant AHORA = Instant.parse("2027-02-13T19:30:00Z");
    private static final String EVENTO = "evento-1";
    private static final String STAFF = "staff-1";

    private final EntradasEnMemoria entradas = new EntradasEnMemoria();
    private final ValidarBoleto validar = new ValidarBoleto(entradas, Clock.fixed(AHORA, ZoneOffset.UTC));
    private final Boleto boleto = entradas.agregar(EVENTO);

    @Test
    void elPrimerEscaneoDejaEntrarYGuardaElUso() {
        UUID escaneo = UUID.randomUUID();

        var resultado = validar.ejecutar(new Escaneo(boleto.codigoQr(), EVENTO, escaneo, STAFF));

        assertEquals(Decision.ACEPTADO, resultado.decision());
        assertFalse(resultado.repetido());
        assertEquals(boleto.boletoId(), resultado.boleto().boletoId());
        assertEquals(new UsoDeBoleto(AHORA, STAFF, escaneo), entradas.usos.get(boleto.boletoId()));
    }

    @Test
    void unSegundoEscaneoSeRechazaYConservaElPrimerUso() {
        var primero = validar.ejecutar(escaneo(boleto, EVENTO, STAFF));

        var segundo = validar.ejecutar(escaneo(boleto, EVENTO, STAFF));

        assertEquals(Decision.YA_USADO, segundo.decision());
        assertEquals(primero.uso(), segundo.uso());
        assertEquals(primero.uso(), entradas.usos.get(boleto.boletoId()));
    }

    @Test
    void reintentarLaMismaLecturaDevuelveElMismoResultado() {
        var lectura = escaneo(boleto, EVENTO, STAFF);
        var primero = validar.ejecutar(lectura);

        var reintento = validar.ejecutar(lectura);

        assertEquals(Decision.ACEPTADO, reintento.decision());
        assertTrue(reintento.repetido());
        assertEquals(primero.uso(), reintento.uso());
    }

    @Test
    void otraPersonaNoPuedeRepetirUnaLecturaAjena() {
        var lectura = escaneo(boleto, EVENTO, STAFF);
        validar.ejecutar(lectura);

        var ajena = validar.ejecutar(new Escaneo(lectura.codigoQr(), EVENTO, lectura.escaneoId(), "staff-2"));

        assertEquals(Decision.YA_USADO, ajena.decision());
    }

    @Test
    void unBoletoDeOtroEventoSeRechazaSinGastarlo() {
        var resultado = validar.ejecutar(escaneo(boleto, "evento-2", STAFF));

        assertEquals(Decision.OTRO_EVENTO, resultado.decision());
        assertNull(resultado.boleto());
        assertTrue(entradas.usos.isEmpty());
        assertEquals(Decision.ACEPTADO, validar.ejecutar(escaneo(boleto, EVENTO, STAFF)).decision());
    }

    @Test
    void unSecretoAlteradoNoSeReconoceAunqueElBoletoExista() {
        String falso = Boleto.codigoPara(boleto.boletoId(), "AAAAAAAAAAAAAAAAAAAAAA");

        var resultado = validar.ejecutar(new Escaneo(falso, EVENTO, UUID.randomUUID(), STAFF));

        assertEquals(Decision.NO_RECONOCIDO, resultado.decision());
        assertTrue(entradas.usos.isEmpty());
    }

    @Test
    void unQrQueNoEsUnBoletoSeRechazaSinConsultarLaBase() {
        var resultado = validar.ejecutar(new Escaneo("https://ejemplo.com/menu", EVENTO, UUID.randomUUID(), STAFF));

        assertEquals(Decision.NO_RECONOCIDO, resultado.decision());
        assertEquals(0, entradas.consultas);
    }

    @Test
    void faltarUnDatoEsUnArgumentoInvalido() {
        assertThrows(ErrorNotificaciones.class,
                () -> validar.ejecutar(new Escaneo(" ", EVENTO, UUID.randomUUID(), STAFF)));
        assertThrows(ErrorNotificaciones.class,
                () -> validar.ejecutar(new Escaneo(boleto.codigoQr(), "", UUID.randomUUID(), STAFF)));
        assertThrows(ErrorNotificaciones.class,
                () -> validar.ejecutar(new Escaneo(boleto.codigoQr(), EVENTO, null, STAFF)));
        assertTrue(entradas.usos.isEmpty());
    }

    private static Escaneo escaneo(Boleto boleto, String evento, String personal) {
        return new Escaneo(boleto.codigoQr(), evento, UUID.randomUUID(), personal);
    }

    private static final class EntradasEnMemoria implements RegistroDeEntradas {
        private final Map<String, Boleto> porCodigo = new HashMap<>();
        private final Map<UUID, UsoDeBoleto> usos = new HashMap<>();
        private int consultas;

        private Boleto agregar(String evento) {
            UUID id = UUID.randomUUID();
            var nuevo = new Boleto(id, UUID.randomUUID(), UUID.randomUUID(), evento, "A-1", "comprador-1",
                    Boleto.codigoPara(id, "abcdefghijklmnopqrstuv"), AHORA);
            porCodigo.put(nuevo.codigoQr(), nuevo);
            return nuevo;
        }

        @Override
        public Optional<Boleto> buscarPorCodigo(String codigoQr) {
            consultas++;
            return Optional.ofNullable(porCodigo.get(codigoQr));
        }

        @Override
        public boolean marcarUsado(UUID boletoId, UsoDeBoleto uso) {
            return usos.putIfAbsent(boletoId, uso) == null;
        }

        @Override
        public Optional<UsoDeBoleto> usoDe(UUID boletoId) {
            return Optional.ofNullable(usos.get(boletoId));
        }
    }
}
