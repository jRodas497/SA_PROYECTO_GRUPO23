package aplicacion

import (
	"context"
	"fmt"
	"regexp"
	"time"

	"github.com/google/uuid"

	"ticketera/pagos/internal/dominio"
)

// SolicitudDeCobro es lo que pide el orquestador de Órdenes.
type SolicitudDeCobro struct {
	OrdenID       uuid.UUID
	ReservaID     uuid.UUID
	MontoCentavos int64
	Moneda        string
}

// ResultadoCobro es el pago de la orden. Creado es false cuando la orden ya tenía pago y la llamada fue una
// repetición.
type ResultadoCobro struct {
	Pago   dominio.Pago
	Creado bool
}

var codigoDeMoneda = regexp.MustCompile(`^[A-Z]{3}$`)

func (s SolicitudDeCobro) validar() error {
	switch {
	case s.OrdenID == uuid.Nil:
		return dominio.Fallo(dominio.ArgumentoInvalido, "ordenId es obligatorio")
	case s.ReservaID == uuid.Nil:
		return dominio.Fallo(dominio.ArgumentoInvalido, "reservaId es obligatorio")
	case s.MontoCentavos < 0:
		return dominio.Fallo(dominio.ArgumentoInvalido, "el monto no puede ser negativo: %d", s.MontoCentavos)
	case !codigoDeMoneda.MatchString(s.Moneda):
		return dominio.Fallo(dominio.ArgumentoInvalido, "la moneda debe ser un código ISO 4217 de tres letras")
	}
	return nil
}

// CobrarOrden cobra una orden con la pasarela simulada.
//
// Es idempotente por orden: si la orden ya tiene pago lo devuelve sin cobrar otra vez ni registrar otro evento. La
// barrera es la restricción UNIQUE (orden_id) de la base, así que también vale con varias réplicas y sin Redis.
// Si la orden ya tiene pago pero la solicitud trae otros datos, responde COBRO_DISTINTO.
type CobrarOrden struct {
	almacen Almacen
	modo    dominio.ModoDeCobro
	retraso time.Duration
	reloj   Reloj
}

// NuevoCobrarOrden arma el caso de uso con el modo de la pasarela y el retraso del modo APROBAR_TARDE.
func NuevoCobrarOrden(almacen Almacen, modo dominio.ModoDeCobro, retrasoTardio time.Duration,
	reloj Reloj) *CobrarOrden {
	return &CobrarOrden{almacen: almacen, modo: modo, retraso: retrasoTardio, reloj: reloj}
}

// Ejecutar cobra la orden, o devuelve el pago que ya tenía.
func (c *CobrarOrden) Ejecutar(ctx context.Context, s SolicitudDeCobro) (ResultadoCobro, error) {
	if err := s.validar(); err != nil {
		return ResultadoCobro{}, err
	}
	existente, hay, err := c.almacen.BuscarPorOrden(ctx, s.OrdenID)
	if err != nil {
		return ResultadoCobro{}, err
	}
	if hay {
		return repeticion(existente, s)
	}

	ahora := instante(c.reloj)
	pago, err := dominio.Cobrar(uuid.New(), s.OrdenID, s.ReservaID, s.MontoCentavos, s.Moneda, c.modo, c.retraso,
		ahora)
	if err != nil {
		return ResultadoCobro{}, err
	}
	var resultado ResultadoCobro
	err = c.almacen.Transaccion(ctx, func(u Unidad) error {
		insertado, err := u.InsertarSiNoExiste(ctx, pago)
		if err != nil {
			return err
		}
		if !insertado {
			// Otra solicitud de la misma orden ganó la carrera entre la búsqueda y el INSERT
			ganador, hay, err := u.BuscarPorOrden(ctx, s.OrdenID)
			if err != nil {
				return err
			}
			if !hay {
				return fmt.Errorf("la orden %s tiene pago pero no se pudo leer", s.OrdenID)
			}
			resultado, err = repeticion(ganador, s)
			return err
		}
		switch pago.Estado {
		case dominio.Aprobado:
			err = u.Registrar(ctx, dominio.AprobadoDe(pago, ahora))
		case dominio.Rechazado:
			err = u.Registrar(ctx, dominio.RechazadoDe(pago, ahora))
		default:
			// PENDIENTE: el evento lo registra AprobarPagosTardios cuando llegue su hora
		}
		if err != nil {
			return err
		}
		resultado = ResultadoCobro{Pago: pago, Creado: true}
		return nil
	})
	if err != nil {
		return ResultadoCobro{}, err
	}
	return resultado, nil
}

// repeticion devuelve el pago existente si la solicitud es la misma; con otros datos es COBRO_DISTINTO.
func repeticion(existente dominio.Pago, s SolicitudDeCobro) (ResultadoCobro, error) {
	if existente.ReservaID != s.ReservaID || existente.MontoCentavos != s.MontoCentavos ||
		existente.Moneda != s.Moneda {
		return ResultadoCobro{}, dominio.Fallo(dominio.CobroDistinto,
			"la orden %s ya tiene un pago con otra reserva o monto", s.OrdenID)
	}
	return ResultadoCobro{Pago: existente, Creado: false}, nil
}
