package dominio

import (
	"time"

	"github.com/google/uuid"
)

// Evento es un evento de dominio de Pagos que el orquestador de Órdenes consume. Solo lo implementan
// PagoAprobado y PagoRechazado. La clave Kafka es la reserva.
type Evento interface {
	Clave() uuid.UUID
	evento()
}

// PagoAprobado corresponde a avro/PagoAprobado.avsc.
type PagoAprobado struct {
	PagoID        uuid.UUID
	OrdenID       uuid.UUID
	ReservaID     uuid.UUID
	MontoCentavos int64
	Moneda        string
	OcurridoEn    time.Time
}

// PagoRechazado corresponde a avro/PagoRechazado.avsc.
type PagoRechazado struct {
	PagoID     uuid.UUID
	OrdenID    uuid.UUID
	ReservaID  uuid.UUID
	Motivo     MotivoRechazo
	OcurridoEn time.Time
}

func (e PagoAprobado) Clave() uuid.UUID  { return e.ReservaID }
func (e PagoRechazado) Clave() uuid.UUID { return e.ReservaID }
func (PagoAprobado) evento()             {}
func (PagoRechazado) evento()            {}

// AprobadoDe arma el PagoAprobado de un pago.
func AprobadoDe(p Pago, ocurridoEn time.Time) PagoAprobado {
	return PagoAprobado{PagoID: p.PagoID, OrdenID: p.OrdenID, ReservaID: p.ReservaID,
		MontoCentavos: p.MontoCentavos, Moneda: p.Moneda, OcurridoEn: ocurridoEn}
}

// RechazadoDe arma el PagoRechazado de un pago.
func RechazadoDe(p Pago, ocurridoEn time.Time) PagoRechazado {
	return PagoRechazado{PagoID: p.PagoID, OrdenID: p.OrdenID, ReservaID: p.ReservaID, Motivo: p.Motivo,
		OcurridoEn: ocurridoEn}
}
