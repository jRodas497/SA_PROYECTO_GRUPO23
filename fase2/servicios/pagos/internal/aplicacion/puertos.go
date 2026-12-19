// Package aplicacion tiene los casos de uso de Pagos: cobrar, consultar, revertir y aprobar los pagos tardíos.
// Son los de la Fase 1 (ticketera.pagos.aplicacion), más ConsultarPago y la regla COBRO_DISTINTO del contrato de
// la Fase 2. No conocen gRPC ni Kafka; la base la ven a través de Almacen.
package aplicacion

import (
	"context"
	"errors"
	"time"

	"github.com/google/uuid"

	"ticketera/pagos/internal/dominio"
)

// Pagos son las operaciones sobre la tabla de pagos. Hay como máximo un pago por orden y las transiciones son
// condicionales: si dos réplicas compiten, la base deja ganar a una sola.
type Pagos interface {
	// InsertarSiNoExiste guarda el pago si la orden todavía no tiene uno; devuelve false si ya lo tenía.
	InsertarSiNoExiste(ctx context.Context, pago dominio.Pago) (bool, error)
	// BuscarPorOrden devuelve el pago de la orden y si existe.
	BuscarPorOrden(ctx context.Context, ordenID uuid.UUID) (dominio.Pago, bool, error)
	// AprobarSiPendiente pasa el pago de PENDIENTE a APROBADO; false si ya no estaba pendiente.
	AprobarSiPendiente(ctx context.Context, pagoID uuid.UUID, ahora time.Time) (bool, error)
	// RevertirSiAprobado pasa el pago de la orden de APROBADO a REVERTIDO; false si no estaba aprobado.
	RevertirSiAprobado(ctx context.Context, ordenID uuid.UUID, ahora time.Time) (bool, error)
}

// Unidad es lo que se puede hacer dentro de una transacción: cambiar pagos y registrar eventos en la Outbox.
// El pago y su evento se guardan juntos o no se guarda ninguno.
type Unidad interface {
	Pagos
	// Registrar guarda el evento en la Outbox. No publica en Kafka: eso lo hace el relay después del commit.
	Registrar(ctx context.Context, evento dominio.Evento) error
}

// ErrBaseNoDisponible indica que no se pudo hablar con la base: está caída, se reinicia o cortó la conexión. No
// dice si un cobro en curso llegó a guardarse. Repetirlo es seguro porque CobrarOrden es idempotente.
var ErrBaseNoDisponible = errors.New("la base de Pagos no está disponible")

// Almacen es la base de datos de Pagos vista por los casos de uso.
type Almacen interface {
	BuscarPorOrden(ctx context.Context, ordenID uuid.UUID) (dominio.Pago, bool, error)
	// PendientesPorAprobar devuelve los pagos PENDIENTE cuya hora ya llegó, los más antiguos primero.
	PendientesPorAprobar(ctx context.Context, ahora time.Time, limite int) ([]dominio.Pago, error)
	// Transaccion ejecuta el trabajo en una transacción; si el trabajo devuelve error, se deshace todo.
	Transaccion(ctx context.Context, trabajo func(Unidad) error) error
}

// Reloj da la hora actual; en las pruebas es fijo.
type Reloj func() time.Time

// instante es la hora en UTC y en microsegundos, la precisión de timestamptz. Así el pago que se devuelve al crear
// es igual al que se lee después de la base.
func instante(reloj Reloj) time.Time {
	return reloj().UTC().Truncate(time.Microsecond)
}
