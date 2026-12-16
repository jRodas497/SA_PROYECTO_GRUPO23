package aplicacion

import (
	"context"

	"ticketera/pagos/internal/dominio"
)

// loteDeTardios es cuántos pagos pendientes revisa cada pasada, igual que en la Fase 1.
const loteDeTardios = 100

// AprobarPagosTardios es la tarea periódica del modo APROBAR_TARDE: aprueba los pagos pendientes cuya hora llegó
// y registra un PagoAprobado por cada uno. La aprobación es condicional (PENDIENTE → APROBADO), así que dos
// pasadas, o dos réplicas, no aprueban dos veces el mismo pago.
type AprobarPagosTardios struct {
	almacen Almacen
	reloj   Reloj
}

func NuevoAprobarPagosTardios(almacen Almacen, reloj Reloj) *AprobarPagosTardios {
	return &AprobarPagosTardios{almacen: almacen, reloj: reloj}
}

// Ejecutar devuelve cuántos pagos aprobó en esta pasada.
func (a *AprobarPagosTardios) Ejecutar(ctx context.Context) (int, error) {
	ahora := instante(a.reloj)
	pendientes, err := a.almacen.PendientesPorAprobar(ctx, ahora, loteDeTardios)
	if err != nil {
		return 0, err
	}
	aprobados := 0
	for _, pago := range pendientes {
		aprobado := false
		err := a.almacen.Transaccion(ctx, func(u Unidad) error {
			ok, err := u.AprobarSiPendiente(ctx, pago.PagoID, ahora)
			if err != nil || !ok {
				return err
			}
			if err := u.Registrar(ctx, dominio.AprobadoDe(pago, ahora)); err != nil {
				return err
			}
			aprobado = true
			return nil
		})
		if err != nil {
			return aprobados, err
		}
		if aprobado {
			aprobados++
		}
	}
	return aprobados, nil
}
