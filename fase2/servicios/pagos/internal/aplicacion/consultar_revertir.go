package aplicacion

import (
	"context"

	"github.com/google/uuid"

	"ticketera/pagos/internal/dominio"
)

// ConsultarPago devuelve el pago de una orden. Sirve para reconciliar después de un timeout: un DEADLINE_EXCEEDED
// no dice si el cobro ocurrió, esta consulta sí.
type ConsultarPago struct {
	almacen Almacen
}

func NuevoConsultarPago(almacen Almacen) *ConsultarPago {
	return &ConsultarPago{almacen: almacen}
}

// Ejecutar responde PAGO_NO_ENCONTRADO si la orden no tiene pago.
func (c *ConsultarPago) Ejecutar(ctx context.Context, ordenID uuid.UUID) (dominio.Pago, error) {
	if ordenID == uuid.Nil {
		return dominio.Pago{}, dominio.Fallo(dominio.ArgumentoInvalido, "ordenId es obligatorio")
	}
	pago, hay, err := c.almacen.BuscarPorOrden(ctx, ordenID)
	if err != nil {
		return dominio.Pago{}, err
	}
	if !hay {
		return dominio.Pago{}, dominio.Fallo(dominio.PagoNoEncontrado, "la orden %s no tiene pago", ordenID)
	}
	return pago, nil
}

// ResultadoReversion corresponde al enum ResultadoReversion de pagos.proto.
type ResultadoReversion string

const (
	Revertido       ResultadoReversion = "REVERTIDO"
	SinPagoAprobado ResultadoReversion = "SIN_PAGO_APROBADO"
)

// Reversion es la respuesta de RevertirPago: el resultado y el pago tal como quedó, si la orden tiene uno.
type Reversion struct {
	Resultado ResultadoReversion
	Pago      dominio.Pago
	HayPago   bool
	// Aplicada es true solo si esta llamada cambió el pago; una repetición responde REVERTIDO con Aplicada=false.
	Aplicada bool
}

// RevertirPago es la compensación del orquestador: revierte el pago aprobado de una orden cuya reserva ya venció.
// Es idempotente: repetirlo responde REVERTIDO sin cambiar nada. No registra eventos, igual que en la Fase 1.
type RevertirPago struct {
	almacen Almacen
	reloj   Reloj
}

func NuevoRevertirPago(almacen Almacen, reloj Reloj) *RevertirPago {
	return &RevertirPago{almacen: almacen, reloj: reloj}
}

func (r *RevertirPago) Ejecutar(ctx context.Context, ordenID uuid.UUID) (Reversion, error) {
	if ordenID == uuid.Nil {
		return Reversion{}, dominio.Fallo(dominio.ArgumentoInvalido, "ordenId es obligatorio")
	}
	ahora := instante(r.reloj)
	var resultado Reversion
	err := r.almacen.Transaccion(ctx, func(u Unidad) error {
		revertido, err := u.RevertirSiAprobado(ctx, ordenID, ahora)
		if err != nil {
			return err
		}
		pago, hay, err := u.BuscarPorOrden(ctx, ordenID)
		if err != nil {
			return err
		}
		resultado = Reversion{Resultado: SinPagoAprobado, Pago: pago, HayPago: hay, Aplicada: revertido}
		if revertido || (hay && pago.Estado == dominio.Revertido) {
			resultado.Resultado = Revertido
		}
		return nil
	})
	if err != nil {
		return Reversion{}, err
	}
	return resultado, nil
}
