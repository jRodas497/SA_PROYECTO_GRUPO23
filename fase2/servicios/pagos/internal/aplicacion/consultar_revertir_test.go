package aplicacion

import (
	"context"
	"testing"

	"github.com/google/uuid"

	"ticketera/pagos/internal/dominio"
)

// RevertirPago: equivalencia con RevertirPagoTest de la Fase 1. ConsultarPago es nuevo en la Fase 2.

func cobrada(t *testing.T, almacen *almacenEnMemoria, reloj *relojFijo, modo dominio.ModoDeCobro) uuid.UUID {
	t.Helper()
	s := solicitud(uuid.New())
	cobrarBien(t, cobrador(almacen, reloj, modo), s)
	return s.OrdenID
}

func TestRevierteUnPagoAprobadoYRepetirloNoCambiaNada(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	revertir := NuevoRevertirPago(almacen, reloj.Ahora)
	orden := cobrada(t, almacen, reloj, dominio.Aprobar)

	for intento := 1; intento <= 2; intento++ {
		r, err := revertir.Ejecutar(context.Background(), orden)
		if err != nil {
			t.Fatal(err)
		}
		if r.Resultado != Revertido || !r.HayPago || r.Pago.Estado != dominio.Revertido {
			t.Fatalf("intento %d: %+v; se esperaba REVERTIDO con el pago revertido", intento, r)
		}
		// Solo la primera llamada cambió el pago; las métricas cuentan reversiones, no llamadas repetidas
		if r.Aplicada != (intento == 1) {
			t.Fatalf("intento %d: Aplicada=%v", intento, r.Aplicada)
		}
	}
	if n := len(almacen.eventos()); n != 1 {
		t.Fatalf("%d eventos; revertir no registra eventos", n)
	}
}

func TestUnPagoRechazadoOInexistenteNoSeRevierte(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	revertir := NuevoRevertirPago(almacen, reloj.Ahora)
	rechazada := cobrada(t, almacen, reloj, dominio.Rechazar)

	r, err := revertir.Ejecutar(context.Background(), rechazada)
	if err != nil || r.Resultado != SinPagoAprobado || !r.HayPago || r.Pago.Estado != dominio.Rechazado {
		t.Fatalf("orden rechazada: %+v, %v; se esperaba SIN_PAGO_APROBADO con el pago tal como está", r, err)
	}

	r, err = revertir.Ejecutar(context.Background(), uuid.New())
	if err != nil || r.Resultado != SinPagoAprobado || r.HayPago {
		t.Fatalf("orden sin pago: %+v, %v; se esperaba SIN_PAGO_APROBADO sin pago", r, err)
	}
}

func TestRevertirExigeLaOrden(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	_, err := NuevoRevertirPago(almacen, reloj.Ahora).Ejecutar(context.Background(), uuid.Nil)
	razonEsperada(t, err, dominio.ArgumentoInvalido)
}

func TestConsultarDevuelveElPagoDeLaOrden(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	orden := cobrada(t, almacen, reloj, dominio.RechazarFondos)

	pago, err := NuevoConsultarPago(almacen).Ejecutar(context.Background(), orden)

	if err != nil || pago.OrdenID != orden || pago.Motivo != dominio.FondosInsuficientes {
		t.Fatalf("ConsultarPago: %+v, %v", pago, err)
	}
}

func TestConsultarUnaOrdenSinPagoEsNoEncontrado(t *testing.T) {
	consultar := NuevoConsultarPago(nuevoAlmacen())

	_, err := consultar.Ejecutar(context.Background(), uuid.New())
	razonEsperada(t, err, dominio.PagoNoEncontrado)

	_, err = consultar.Ejecutar(context.Background(), uuid.Nil)
	razonEsperada(t, err, dominio.ArgumentoInvalido)
}
