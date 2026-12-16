// Package dominio tiene las reglas del cobro simulado, portadas del módulo Pagos de la Fase 1
// (ticketera.pagos.dominio). No conoce la base de datos, gRPC ni Kafka.
package dominio

import (
	"strings"
	"time"

	"github.com/google/uuid"
)

// EstadoPago es el estado de un pago. PENDIENTE solo existe con el modo APROBAR_TARDE; REVERTIDO es la
// compensación de un pago aprobado cuya reserva ya había vencido. Los textos son los de la columna estado.
type EstadoPago string

const (
	Pendiente EstadoPago = "PENDIENTE"
	Aprobado  EstadoPago = "APROBADO"
	Rechazado EstadoPago = "RECHAZADO"
	Revertido EstadoPago = "REVERTIDO"
)

// MotivoRechazo son los símbolos del enum MotivoRechazo de avro/PagoRechazado.avsc. SinMotivo es la ausencia de
// motivo (NULL en la base).
type MotivoRechazo string

const (
	SinMotivo           MotivoRechazo = ""
	TarjetaRechazada    MotivoRechazo = "TARJETA_RECHAZADA"
	FondosInsuficientes MotivoRechazo = "FONDOS_INSUFICIENTES"
)

// ModoDeCobro es el comportamiento de la pasarela simulada, para probar cada camino de la Saga:
//   - APROBAR aprueba al cobrar.
//   - RECHAZAR y RECHAZAR_FONDOS rechazan con TARJETA_RECHAZADA o FONDOS_INSUFICIENTES.
//   - APROBAR_TARDE deja el pago pendiente y lo aprueba después del retraso, cuando la reserva ya venció. Así se
//     prueba la compensación del pago tardío.
type ModoDeCobro string

const (
	Aprobar        ModoDeCobro = "APROBAR"
	Rechazar       ModoDeCobro = "RECHAZAR"
	RechazarFondos ModoDeCobro = "RECHAZAR_FONDOS"
	AprobarTarde   ModoDeCobro = "APROBAR_TARDE"
)

// ModoDesdeTexto valida el modo que llega en PAGOS_MODO. Distingue mayúsculas, igual que el enum de la Fase 1.
func ModoDesdeTexto(texto string) (ModoDeCobro, error) {
	switch modo := ModoDeCobro(texto); modo {
	case Aprobar, Rechazar, RechazarFondos, AprobarTarde:
		return modo, nil
	default:
		return "", Fallo(ArgumentoInvalido, "modo de cobro desconocido: %q", texto)
	}
}

// Pago es el cobro simulado de una orden. Hay un solo pago por orden: la orden es la clave idempotente del intento
// de compra.
//
// Invariante: tiene motivo si y solo si está RECHAZADO.
type Pago struct {
	PagoID        uuid.UUID
	OrdenID       uuid.UUID
	ReservaID     uuid.UUID
	MontoCentavos int64
	Moneda        string
	Estado        EstadoPago
	Motivo        MotivoRechazo
	// AprobarEn es cuándo se aprueba un pago PENDIENTE del modo APROBAR_TARDE; en los demás casos es cero.
	AprobarEn time.Time
	CreadoEn  time.Time
}

// Validar revisa los datos obligatorios y el invariante del motivo, como el constructor del record de la Fase 1.
func (p Pago) Validar() error {
	switch {
	case p.PagoID == uuid.Nil:
		return Fallo(ArgumentoInvalido, "pagoId es obligatorio")
	case p.OrdenID == uuid.Nil:
		return Fallo(ArgumentoInvalido, "ordenId es obligatorio")
	case p.ReservaID == uuid.Nil:
		return Fallo(ArgumentoInvalido, "reservaId es obligatorio")
	case strings.TrimSpace(p.Moneda) == "":
		return Fallo(ArgumentoInvalido, "moneda es obligatoria")
	case p.CreadoEn.IsZero():
		return Fallo(ArgumentoInvalido, "creadoEn es obligatorio")
	case p.MontoCentavos < 0:
		return Fallo(ArgumentoInvalido, "el monto no puede ser negativo: %d", p.MontoCentavos)
	}
	switch p.Estado {
	case Pendiente, Aprobado, Rechazado, Revertido:
	default:
		return Fallo(ArgumentoInvalido, "estado desconocido: %q", p.Estado)
	}
	if (p.Estado == Rechazado) != (p.Motivo != SinMotivo) {
		return Fallo(TransicionInvalida, "un pago %s no puede tener motivo=%q", p.Estado, p.Motivo)
	}
	return nil
}

// Cobrar decide el resultado del cobro según el modo de la pasarela simulada.
func Cobrar(pagoID, ordenID, reservaID uuid.UUID, montoCentavos int64, moneda string, modo ModoDeCobro,
	retrasoTardio time.Duration, ahora time.Time) (Pago, error) {
	pago := Pago{PagoID: pagoID, OrdenID: ordenID, ReservaID: reservaID, MontoCentavos: montoCentavos,
		Moneda: moneda, CreadoEn: ahora}
	switch modo {
	case Aprobar:
		pago.Estado = Aprobado
	case Rechazar:
		pago.Estado, pago.Motivo = Rechazado, TarjetaRechazada
	case RechazarFondos:
		pago.Estado, pago.Motivo = Rechazado, FondosInsuficientes
	case AprobarTarde:
		pago.Estado, pago.AprobarEn = Pendiente, ahora.Add(retrasoTardio)
	default:
		return Pago{}, Fallo(ArgumentoInvalido, "modo de cobro desconocido: %q", modo)
	}
	if err := pago.Validar(); err != nil {
		return Pago{}, err
	}
	return pago, nil
}

// ListoParaAprobar dice si un pago PENDIENTE ya llegó a su hora de aprobación.
func (p Pago) ListoParaAprobar(ahora time.Time) bool {
	return p.Estado == Pendiente && !p.AprobarEn.IsZero() && !ahora.Before(p.AprobarEn)
}
