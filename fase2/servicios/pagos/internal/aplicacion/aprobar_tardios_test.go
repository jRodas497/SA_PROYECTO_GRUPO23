package aplicacion

import (
	"context"
	"testing"
	"time"

	"github.com/google/uuid"

	"ticketera/pagos/internal/dominio"
)

// Pruebas de equivalencia con AprobarPagosTardiosTest de la Fase 1.

func TestAntesDelRetrasoNoApruebaNada(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	cobrarBien(t, cobrador(almacen, reloj, dominio.AprobarTarde), solicitud(uuid.New()))
	reloj.avanzar(retraso - time.Second)

	aprobados, err := NuevoAprobarPagosTardios(almacen, reloj.Ahora).Ejecutar(context.Background())

	if err != nil || aprobados != 0 {
		t.Fatalf("aprobó %d (%v); se esperaba 0", aprobados, err)
	}
	if n := len(almacen.eventos()); n != 0 {
		t.Fatalf("%d eventos; se esperaba ninguno", n)
	}
}

func TestCumplidoElRetrasoApruebaCadaPagoUnaSolaVezConSuEvento(t *testing.T) {
	almacen, reloj := nuevoAlmacen(), &relojFijo{ahora}
	cobrarTarde := cobrador(almacen, reloj, dominio.AprobarTarde)
	aprobar := NuevoAprobarPagosTardios(almacen, reloj.Ahora)
	primera := solicitud(uuid.New())
	cobrarBien(t, cobrarTarde, primera)
	reloj.avanzar(5 * time.Second)
	segunda := solicitud(uuid.New())
	segunda.MontoCentavos = 30_000
	cobrarBien(t, cobrarTarde, segunda)
	reloj.avanzar(retraso)

	primeraPasada, err1 := aprobar.Ejecutar(context.Background())
	segundaPasada, err2 := aprobar.Ejecutar(context.Background())

	if err1 != nil || err2 != nil || primeraPasada != 2 || segundaPasada != 0 {
		t.Fatalf("pasadas %d y %d (%v, %v); se esperaba 2 y luego 0", primeraPasada, segundaPasada, err1, err2)
	}
	pago, _, _ := almacen.BuscarPorOrden(context.Background(), primera.OrdenID)
	if pago.Estado != dominio.Aprobado {
		t.Fatalf("estado %s; se esperaba APROBADO", pago.Estado)
	}
	eventos := almacen.eventos()
	if len(eventos) != 2 {
		t.Fatalf("%d eventos; se esperaban 2", len(eventos))
	}
	evento, ok := eventos[0].(dominio.PagoAprobado)
	if !ok || evento.OrdenID != primera.OrdenID || !evento.OcurridoEn.Equal(reloj.Ahora()) {
		t.Fatalf("primer evento %+v; se esperaba el PagoAprobado de la primera orden a la hora actual", eventos[0])
	}
}
