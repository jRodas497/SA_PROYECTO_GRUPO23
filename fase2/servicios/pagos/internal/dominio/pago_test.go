package dominio

import (
	"testing"
	"time"

	"github.com/google/uuid"
)

// Pruebas de equivalencia con PagoTest de la Fase 1 (nucleo-aplicacion, ticketera.pagos.dominio).

var (
	ahora   = time.Date(2026, 12, 11, 21, 0, 0, 0, time.UTC)
	orden   = uuid.New()
	reserva = uuid.New()
)

func cobrar(t *testing.T, modo ModoDeCobro) Pago {
	t.Helper()
	pago, err := Cobrar(uuid.New(), orden, reserva, 45_000, "GTQ", modo, 11*time.Minute, ahora)
	if err != nil {
		t.Fatalf("Cobrar(%s): error inesperado %v", modo, err)
	}
	return pago
}

func razonEsperada(t *testing.T, err error, razon Razon) {
	t.Helper()
	obtenida, ok := RazonDe(err)
	if !ok || obtenida != razon {
		t.Fatalf("se esperaba un error %s, se obtuvo %v", razon, err)
	}
}

func TestCadaModoDejaElPagoEnSuEstado(t *testing.T) {
	casos := []struct {
		modo   ModoDeCobro
		estado EstadoPago
		motivo MotivoRechazo
	}{
		{Aprobar, Aprobado, SinMotivo},
		{Rechazar, Rechazado, TarjetaRechazada},
		{RechazarFondos, Rechazado, FondosInsuficientes},
	}
	for _, c := range casos {
		pago := cobrar(t, c.modo)
		if pago.Estado != c.estado || pago.Motivo != c.motivo {
			t.Errorf("modo %s: estado %s y motivo %q; se esperaba %s y %q", c.modo, pago.Estado, pago.Motivo,
				c.estado, c.motivo)
		}
		if !pago.AprobarEn.IsZero() {
			t.Errorf("modo %s: solo el modo tardío tiene hora de aprobación", c.modo)
		}
	}
}

func TestElModoTardeDejaElPagoPendienteHastaElRetraso(t *testing.T) {
	tarde := cobrar(t, AprobarTarde)
	if tarde.Estado != Pendiente {
		t.Fatalf("estado %s, se esperaba PENDIENTE", tarde.Estado)
	}
	if !tarde.AprobarEn.Equal(ahora.Add(11 * time.Minute)) {
		t.Fatalf("aprobarEn %v, se esperaba %v", tarde.AprobarEn, ahora.Add(11*time.Minute))
	}
	if tarde.ListoParaAprobar(ahora.Add(10 * time.Minute)) {
		t.Error("no debe estar listo antes del retraso")
	}
	if !tarde.ListoParaAprobar(ahora.Add(11 * time.Minute)) {
		t.Error("debe estar listo al cumplirse el retraso")
	}
	if cobrar(t, Aprobar).ListoParaAprobar(ahora.Add(time.Hour)) {
		t.Error("un pago aprobado no se vuelve a aprobar")
	}
}

func TestSoloUnPagoRechazadoTieneMotivo(t *testing.T) {
	aprobadoConMotivo := Pago{PagoID: uuid.New(), OrdenID: orden, ReservaID: reserva, MontoCentavos: 45_000,
		Moneda: "GTQ", Estado: Aprobado, Motivo: TarjetaRechazada, CreadoEn: ahora}
	razonEsperada(t, aprobadoConMotivo.Validar(), TransicionInvalida)

	rechazadoSinMotivo := aprobadoConMotivo
	rechazadoSinMotivo.Estado, rechazadoSinMotivo.Motivo = Rechazado, SinMotivo
	razonEsperada(t, rechazadoSinMotivo.Validar(), TransicionInvalida)
}

func TestExigeLosDatosDelCobro(t *testing.T) {
	_, err := Cobrar(uuid.New(), uuid.Nil, reserva, 45_000, "GTQ", Aprobar, 0, ahora)
	razonEsperada(t, err, ArgumentoInvalido)

	_, err = Cobrar(uuid.New(), orden, reserva, -1, "GTQ", Aprobar, 0, ahora)
	razonEsperada(t, err, ArgumentoInvalido)

	_, err = Cobrar(uuid.New(), orden, reserva, 45_000, " ", Aprobar, 0, ahora)
	razonEsperada(t, err, ArgumentoInvalido)

	_, err = Cobrar(uuid.New(), orden, reserva, 45_000, "GTQ", ModoDeCobro("REGALAR"), 0, ahora)
	razonEsperada(t, err, ArgumentoInvalido)
}

func TestLosEventosLlevanElResultadoDelCobro(t *testing.T) {
	aprobado := cobrar(t, Aprobar)
	evento := AprobadoDe(aprobado, ahora)
	if evento.PagoID != aprobado.PagoID || evento.OrdenID != orden || evento.ReservaID != reserva ||
		evento.MontoCentavos != 45_000 || evento.Moneda != "GTQ" || !evento.OcurridoEn.Equal(ahora) {
		t.Errorf("PagoAprobado no copia el pago: %+v", evento)
	}

	rechazo := RechazadoDe(cobrar(t, Rechazar), ahora)
	if rechazo.Motivo != TarjetaRechazada || rechazo.OrdenID != orden {
		t.Errorf("PagoRechazado no copia el pago: %+v", rechazo)
	}
}

// Nuevo en la Fase 2: el modo llega como texto desde PAGOS_MODO.
func TestModoDeCobroDesdeTexto(t *testing.T) {
	for _, texto := range []string{"APROBAR", "RECHAZAR", "RECHAZAR_FONDOS", "APROBAR_TARDE"} {
		modo, err := ModoDesdeTexto(texto)
		if err != nil || string(modo) != texto {
			t.Errorf("ModoDesdeTexto(%q) = %q, %v", texto, modo, err)
		}
	}
	_, err := ModoDesdeTexto("aprobar")
	razonEsperada(t, err, ArgumentoInvalido)
}
