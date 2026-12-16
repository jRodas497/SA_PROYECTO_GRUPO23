package aplicacion

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/google/uuid"

	"ticketera/pagos/internal/dominio"
)

// Pruebas de equivalencia con CobrarOrdenTest de la Fase 1, más las reglas nuevas del contrato de la Fase 2
// (COBRO_DISTINTO, moneda ISO 4217 y atomicidad con la Outbox).

var (
	ahora   = time.Date(2026, 12, 11, 21, 0, 0, 0, time.UTC)
	retraso = 630 * time.Second
)

func cobrador(almacen *almacenEnMemoria, reloj *relojFijo, modo dominio.ModoDeCobro) *CobrarOrden {
	return NuevoCobrarOrden(almacen, modo, retraso, reloj.Ahora)
}

func solicitud(ordenID uuid.UUID) SolicitudDeCobro {
	return SolicitudDeCobro{OrdenID: ordenID, ReservaID: uuid.New(), MontoCentavos: 45_000, Moneda: "GTQ"}
}

func cobrarBien(t *testing.T, c *CobrarOrden, s SolicitudDeCobro) ResultadoCobro {
	t.Helper()
	r, err := c.Ejecutar(context.Background(), s)
	if err != nil {
		t.Fatalf("Ejecutar: error inesperado %v", err)
	}
	return r
}

func razonEsperada(t *testing.T, err error, razon dominio.Razon) {
	t.Helper()
	if obtenida, ok := dominio.RazonDe(err); !ok || obtenida != razon {
		t.Fatalf("se esperaba un error %s, se obtuvo %v", razon, err)
	}
}

func TestConAprobarElPagoQuedaAprobadoYRegistraPagoAprobado(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	orden := uuid.New()

	r := cobrarBien(t, cobrador(almacen, reloj, dominio.Aprobar), solicitud(orden))

	if !r.Creado || r.Pago.Estado != dominio.Aprobado {
		t.Fatalf("resultado %+v; se esperaba un pago nuevo APROBADO", r)
	}
	eventos := almacen.eventos()
	if len(eventos) != 1 {
		t.Fatalf("%d eventos; se esperaba 1", len(eventos))
	}
	aprobado, ok := eventos[0].(dominio.PagoAprobado)
	if !ok || aprobado.OrdenID != orden || aprobado.MontoCentavos != 45_000 {
		t.Fatalf("evento %+v; se esperaba el PagoAprobado de la orden", eventos[0])
	}
}

func TestConRechazarElPagoQuedaRechazadoYRegistraPagoRechazadoConSuMotivo(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}

	tarjeta := cobrarBien(t, cobrador(almacen, reloj, dominio.Rechazar), solicitud(uuid.New()))
	fondos := cobrarBien(t, cobrador(almacen, reloj, dominio.RechazarFondos), solicitud(uuid.New()))

	if tarjeta.Pago.Estado != dominio.Rechazado || fondos.Pago.Motivo != dominio.FondosInsuficientes {
		t.Fatalf("pagos %+v y %+v", tarjeta.Pago, fondos.Pago)
	}
	eventos := almacen.eventos()
	primero, ok1 := eventos[0].(dominio.PagoRechazado)
	segundo, ok2 := eventos[1].(dominio.PagoRechazado)
	if !ok1 || !ok2 || primero.Motivo != dominio.TarjetaRechazada || segundo.Motivo != dominio.FondosInsuficientes {
		t.Fatalf("eventos %+v; se esperaban dos PagoRechazado con su motivo", eventos)
	}
}

func TestConAprobarTardeElPagoQuedaPendienteSinEvento(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}

	r := cobrarBien(t, cobrador(almacen, reloj, dominio.AprobarTarde), solicitud(uuid.New()))

	if r.Pago.Estado != dominio.Pendiente || !r.Pago.AprobarEn.Equal(ahora.Add(retraso)) {
		t.Fatalf("pago %+v; se esperaba PENDIENTE hasta %v", r.Pago, ahora.Add(retraso))
	}
	if n := len(almacen.eventos()); n != 0 {
		t.Fatalf("%d eventos; un pago pendiente no registra evento", n)
	}
}

func TestCobrarDosVecesLaMismaOrdenNoCobraDosVeces(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	cobrar := cobrador(almacen, reloj, dominio.Aprobar)
	s := solicitud(uuid.New())

	primero := cobrarBien(t, cobrar, s)
	segundo := cobrarBien(t, cobrar, s)

	if !primero.Creado || segundo.Creado {
		t.Fatalf("creado %v y %v; se esperaba true y luego false", primero.Creado, segundo.Creado)
	}
	if primero.Pago != segundo.Pago {
		t.Fatalf("la repetición devolvió otro pago: %+v y %+v", primero.Pago, segundo.Pago)
	}
	if n := len(almacen.eventos()); n != 1 {
		t.Fatalf("%d eventos; se esperaba 1", n)
	}
}

func TestSiOtroCobroGanaLaCarreraDevuelveEseSinOtroEvento(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	s := solicitud(uuid.New())
	ganador, err := dominio.Cobrar(uuid.New(), s.OrdenID, s.ReservaID, s.MontoCentavos, s.Moneda, dominio.Aprobar,
		retraso, ahora)
	if err != nil {
		t.Fatal(err)
	}
	almacen.antesDeTransaccion = func(u Unidad) {
		if _, err := u.InsertarSiNoExiste(context.Background(), ganador); err != nil {
			t.Fatal(err)
		}
	}

	r := cobrarBien(t, cobrador(almacen, reloj, dominio.Aprobar), s)

	if r.Creado || r.Pago != ganador {
		t.Fatalf("resultado %+v; se esperaba el pago ganador con creado=false", r)
	}
	if n := len(almacen.eventos()); n != 0 {
		t.Fatalf("%d eventos; el perdedor no registra evento", n)
	}
}

func TestExigeLaOrdenYUnMontoValido(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	cobrar := cobrador(almacen, reloj, dominio.Aprobar)

	sinOrden := solicitud(uuid.Nil)
	_, err := cobrar.Ejecutar(context.Background(), sinOrden)
	razonEsperada(t, err, dominio.ArgumentoInvalido)

	negativo := solicitud(uuid.New())
	negativo.MontoCentavos = -5
	_, err = cobrar.Ejecutar(context.Background(), negativo)
	razonEsperada(t, err, dominio.ArgumentoInvalido)

	if n := len(almacen.eventos()); n != 0 {
		t.Fatalf("%d eventos; una solicitud inválida no registra nada", n)
	}
}

func TestLaMonedaDebeSerUnCodigoDeTresLetras(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	cobrar := cobrador(almacen, reloj, dominio.Aprobar)
	for _, moneda := range []string{"", "gtq", "GT", "QUETZAL"} {
		s := solicitud(uuid.New())
		s.Moneda = moneda
		_, err := cobrar.Ejecutar(context.Background(), s)
		razonEsperada(t, err, dominio.ArgumentoInvalido)
	}
}

func TestLaMismaOrdenConOtraReservaOMontoEsCobroDistinto(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	cobrar := cobrador(almacen, reloj, dominio.Aprobar)
	original := solicitud(uuid.New())
	cobrarBien(t, cobrar, original)

	otraReserva := original
	otraReserva.ReservaID = uuid.New()
	otroMonto := original
	otroMonto.MontoCentavos++
	otraMoneda := original
	otraMoneda.Moneda = "USD"
	for _, s := range []SolicitudDeCobro{otraReserva, otroMonto, otraMoneda} {
		_, err := cobrar.Ejecutar(context.Background(), s)
		razonEsperada(t, err, dominio.CobroDistinto)
	}
	if n := len(almacen.eventos()); n != 1 {
		t.Fatalf("%d eventos; se esperaba solo el del cobro original", n)
	}
}

func TestSiNoSePuedeRegistrarElEventoTampocoQuedaElPago(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	almacen.fallaAlRegistrar = errOutbox
	s := solicitud(uuid.New())

	_, err := cobrador(almacen, reloj, dominio.Aprobar).Ejecutar(context.Background(), s)

	if !errors.Is(err, errOutbox) {
		t.Fatalf("error %v; se esperaba la falla de la Outbox", err)
	}
	if _, existe, _ := almacen.BuscarPorOrden(context.Background(), s.OrdenID); existe {
		t.Fatal("el pago quedó guardado sin su evento")
	}
}

func TestLasHorasSeGuardanEnMicrosegundosUTC(t *testing.T) {
	almacen := nuevoAlmacen()
	guatemala := time.FixedZone("GT", -6*60*60)
	reloj := &relojFijo{time.Date(2026, 12, 11, 15, 0, 0, 123456789, guatemala)}

	r := cobrarBien(t, cobrador(almacen, reloj, dominio.AprobarTarde), solicitud(uuid.New()))

	esperado := time.Date(2026, 12, 11, 21, 0, 0, 123456000, time.UTC)
	if !r.Pago.CreadoEn.Equal(esperado) || r.Pago.CreadoEn.Location() != time.UTC {
		t.Fatalf("creadoEn %v; se esperaba %v, como lo guarda PostgreSQL", r.Pago.CreadoEn, esperado)
	}
	if r.Pago.AprobarEn.Nanosecond()%1000 != 0 {
		t.Fatalf("aprobarEn %v conserva nanosegundos", r.Pago.AprobarEn)
	}
}
