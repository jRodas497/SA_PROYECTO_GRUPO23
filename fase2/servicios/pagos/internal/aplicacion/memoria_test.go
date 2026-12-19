package aplicacion

import (
	"context"
	"errors"
	"sort"
	"sync"
	"time"

	"github.com/google/uuid"

	"ticketera/pagos/internal/dominio"
)

// almacenEnMemoria es el doble de prueba de Almacen, equivalente a PagosEnMemoria de la Fase 1. Una transacción
// que devuelve error deshace sus cambios, igual que PostgreSQL.
type almacenEnMemoria struct {
	mu    sync.Mutex
	datos datosEnMemoria
	// antesDeTransaccion simula a otra solicitud que escribe justo antes de que empiece la transacción.
	antesDeTransaccion func(u Unidad)
	// fallaAlRegistrar hace fallar la escritura en la Outbox, para probar que el pago tampoco se guarda.
	fallaAlRegistrar error
}

type datosEnMemoria struct {
	pagos   map[uuid.UUID]dominio.Pago // por orden
	eventos []dominio.Evento
	falla   error
}

func nuevoAlmacen() *almacenEnMemoria {
	return &almacenEnMemoria{datos: datosEnMemoria{pagos: map[uuid.UUID]dominio.Pago{}}}
}

func (a *almacenEnMemoria) eventos() []dominio.Evento {
	a.mu.Lock()
	defer a.mu.Unlock()
	return append([]dominio.Evento(nil), a.datos.eventos...)
}

func (a *almacenEnMemoria) Transaccion(ctx context.Context, trabajo func(Unidad) error) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.antesDeTransaccion != nil {
		a.antesDeTransaccion(&a.datos)
	}
	copiaPagos := make(map[uuid.UUID]dominio.Pago, len(a.datos.pagos))
	for k, v := range a.datos.pagos {
		copiaPagos[k] = v
	}
	copiaEventos := len(a.datos.eventos)
	a.datos.falla = a.fallaAlRegistrar
	if err := trabajo(&a.datos); err != nil {
		a.datos.pagos, a.datos.eventos = copiaPagos, a.datos.eventos[:copiaEventos]
		return err
	}
	return nil
}

func (a *almacenEnMemoria) BuscarPorOrden(ctx context.Context, ordenID uuid.UUID) (dominio.Pago, bool, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.datos.BuscarPorOrden(ctx, ordenID)
}

func (a *almacenEnMemoria) PendientesPorAprobar(ctx context.Context, ahora time.Time, limite int) ([]dominio.Pago,
	error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	var pendientes []dominio.Pago
	for _, p := range a.datos.pagos {
		if p.Estado == dominio.Pendiente && !p.AprobarEn.After(ahora) {
			pendientes = append(pendientes, p)
		}
	}
	sort.Slice(pendientes, func(i, j int) bool { return pendientes[i].AprobarEn.Before(pendientes[j].AprobarEn) })
	if len(pendientes) > limite {
		pendientes = pendientes[:limite]
	}
	return pendientes, nil
}

func (d *datosEnMemoria) InsertarSiNoExiste(_ context.Context, p dominio.Pago) (bool, error) {
	if _, existe := d.pagos[p.OrdenID]; existe {
		return false, nil
	}
	d.pagos[p.OrdenID] = p
	return true, nil
}

func (d *datosEnMemoria) BuscarPorOrden(_ context.Context, ordenID uuid.UUID) (dominio.Pago, bool, error) {
	p, ok := d.pagos[ordenID]
	return p, ok, nil
}

func (d *datosEnMemoria) AprobarSiPendiente(_ context.Context, pagoID uuid.UUID, _ time.Time) (bool, error) {
	for orden, p := range d.pagos {
		if p.PagoID == pagoID && p.Estado == dominio.Pendiente {
			p.Estado = dominio.Aprobado
			d.pagos[orden] = p
			return true, nil
		}
	}
	return false, nil
}

func (d *datosEnMemoria) RevertirSiAprobado(_ context.Context, ordenID uuid.UUID, _ time.Time) (bool, error) {
	p, ok := d.pagos[ordenID]
	if !ok || p.Estado != dominio.Aprobado {
		return false, nil
	}
	p.Estado = dominio.Revertido
	d.pagos[ordenID] = p
	return true, nil
}

func (d *datosEnMemoria) Registrar(_ context.Context, e dominio.Evento) error {
	if d.falla != nil {
		return d.falla
	}
	d.eventos = append(d.eventos, e)
	return nil
}

// relojFijo da siempre la misma hora hasta que la prueba lo avanza.
type relojFijo struct{ ahora time.Time }

func (r *relojFijo) Ahora() time.Time        { return r.ahora }
func (r *relojFijo) avanzar(d time.Duration) { r.ahora = r.ahora.Add(d) }

var errOutbox = errors.New("outbox no disponible")
