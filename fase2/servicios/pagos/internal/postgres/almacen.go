package postgres

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/correlacion"
	"ticketera/pagos/internal/dominio"
	"ticketera/pagos/internal/trazas"
)

// Tópicos de la Fase 1 (fase1/infra/kafka/topicos.txt).
const (
	TopicoPagoAprobado  = "pago-aprobado"
	TopicoPagoRechazado = "pago-rechazado"
)

const columnas = "pago_id, orden_id, reserva_id, monto_centavos, moneda, estado, motivo, aprobar_en, creado_en"

// consultor es lo común entre el pool y una transacción.
type consultor interface {
	Exec(ctx context.Context, sql string, args ...any) (pgconn.CommandTag, error)
	Query(ctx context.Context, sql string, args ...any) (pgx.Rows, error)
	QueryRow(ctx context.Context, sql string, args ...any) pgx.Row
}

// Almacen implementa aplicacion.Almacen. El pago se inserta con ON CONFLICT sobre orden_id, y aprobar y revertir
// son UPDATE condicionados al estado: si compiten, PostgreSQL deja ganar a uno solo.
type Almacen struct {
	pool *pgxpool.Pool
}

var _ aplicacion.Almacen = (*Almacen)(nil)

func NuevoAlmacen(pool *pgxpool.Pool) *Almacen {
	return &Almacen{pool: pool}
}

func (a *Almacen) BuscarPorOrden(ctx context.Context, ordenID uuid.UUID) (dominio.Pago, bool, error) {
	pago, hay, err := buscarPorOrden(ctx, a.pool, ordenID)
	return pago, hay, traducir(err)
}

func (a *Almacen) PendientesPorAprobar(ctx context.Context, ahora time.Time, limite int) ([]dominio.Pago, error) {
	filas, err := a.pool.Query(ctx, "SELECT "+columnas+` FROM pagos.pagos
		WHERE estado = 'PENDIENTE' AND aprobar_en <= $1 ORDER BY aprobar_en LIMIT $2`, ahora, limite)
	if err != nil {
		return nil, traducir(err)
	}
	pagos, err := pgx.CollectRows(filas, func(f pgx.CollectableRow) (dominio.Pago, error) { return leer(f) })
	return pagos, traducir(err)
}

// Transaccion ejecuta el trabajo con BEGIN/COMMIT; si el trabajo devuelve error, hace ROLLBACK.
func (a *Almacen) Transaccion(ctx context.Context, trabajo func(aplicacion.Unidad) error) error {
	return traducir(pgx.BeginFunc(ctx, a.pool, func(tx pgx.Tx) error {
		return trabajo(unidad{db: tx})
	}))
}

// Ping comprueba que la base responde; lo usa la salud del servicio (readiness).
func (a *Almacen) Ping(ctx context.Context) error {
	return traducir(a.pool.Ping(ctx))
}

// unidad son las operaciones dentro de una transacción.
type unidad struct {
	db consultor
}

func (u unidad) InsertarSiNoExiste(ctx context.Context, p dominio.Pago) (bool, error) {
	etiqueta, err := u.db.Exec(ctx, "INSERT INTO pagos.pagos ("+columnas+`, actualizado_en)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $9) ON CONFLICT (orden_id) DO NOTHING`,
		p.PagoID, p.OrdenID, p.ReservaID, p.MontoCentavos, p.Moneda, string(p.Estado), textoONulo(string(p.Motivo)),
		horaONula(p.AprobarEn), p.CreadoEn)
	if err != nil {
		return false, err
	}
	return etiqueta.RowsAffected() == 1, nil
}

func (u unidad) BuscarPorOrden(ctx context.Context, ordenID uuid.UUID) (dominio.Pago, bool, error) {
	return buscarPorOrden(ctx, u.db, ordenID)
}

func (u unidad) AprobarSiPendiente(ctx context.Context, pagoID uuid.UUID, ahora time.Time) (bool, error) {
	etiqueta, err := u.db.Exec(ctx, `UPDATE pagos.pagos SET estado = 'APROBADO', actualizado_en = $1
		WHERE pago_id = $2 AND estado = 'PENDIENTE'`, ahora, pagoID)
	return err == nil && etiqueta.RowsAffected() == 1, err
}

func (u unidad) RevertirSiAprobado(ctx context.Context, ordenID uuid.UUID, ahora time.Time) (bool, error) {
	etiqueta, err := u.db.Exec(ctx, `UPDATE pagos.pagos SET estado = 'REVERTIDO', actualizado_en = $1
		WHERE orden_id = $2 AND estado = 'APROBADO'`, ahora, ordenID)
	return err == nil && etiqueta.RowsAffected() == 1, err
}

// Registrar escribe el evento en pagos.outbox. El payload lleva los campos de su .avsc en camelCase, con la hora
// en milisegundos UTC y el motivo como texto del enum, igual que la Outbox de la Fase 1; el relay lo serializa a
// Avro. El id de la fila es el eventId.
func (u unidad) Registrar(ctx context.Context, evento dominio.Evento) error {
	eventID := uuid.New()
	var tipo, topico string
	var payload map[string]any
	switch e := evento.(type) {
	case dominio.PagoAprobado:
		tipo, topico = "PagoAprobado", TopicoPagoAprobado
		payload = base(eventID, e.OcurridoEn, e.ReservaID, e.OrdenID, e.PagoID)
		payload["montoCentavos"], payload["moneda"] = e.MontoCentavos, e.Moneda
	case dominio.PagoRechazado:
		tipo, topico = "PagoRechazado", TopicoPagoRechazado
		payload = base(eventID, e.OcurridoEn, e.ReservaID, e.OrdenID, e.PagoID)
		payload["motivo"] = string(e.Motivo)
	default:
		return fmt.Errorf("evento de pagos desconocido: %T", evento)
	}
	json, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	_, err = u.db.Exec(ctx, `INSERT INTO pagos.outbox (id, tipo_evento, topico, clave, payload, correlation_id)
		VALUES ($1, $2, $3, $4, $5, $6)`,
		eventID, tipo, topico, evento.Clave().String(), json, correlacion.AceptarONuevo(correlacion.De(ctx)))
	if err != nil {
		return err
	}
	if traceparent := trazas.De(ctx); traceparent != "" {
		_, err = u.db.Exec(ctx, "INSERT INTO pagos.outbox_trazas (evento_id, traceparent) VALUES ($1, $2)", eventID, traceparent)
	}
	return err
}

func base(eventID uuid.UUID, ocurrido time.Time, reserva, orden, pago uuid.UUID) map[string]any {
	return map[string]any{
		"eventId":    eventID.String(),
		"occurredAt": ocurrido.UnixMilli(),
		"reservaId":  reserva.String(),
		"ordenId":    orden.String(),
		"pagoId":     pago.String(),
	}
}

func buscarPorOrden(ctx context.Context, db consultor, ordenID uuid.UUID) (dominio.Pago, bool, error) {
	filas, err := db.Query(ctx, "SELECT "+columnas+" FROM pagos.pagos WHERE orden_id = $1", ordenID)
	if err != nil {
		return dominio.Pago{}, false, err
	}
	pago, err := pgx.CollectExactlyOneRow(filas, func(f pgx.CollectableRow) (dominio.Pago, error) { return leer(f) })
	if errors.Is(err, pgx.ErrNoRows) {
		return dominio.Pago{}, false, nil
	}
	return pago, err == nil, err
}

// leer arma el pago de una fila. pgx entrega timestamptz en la zona local del proceso; se pasa a UTC para que el
// pago leído sea igual al creado.
func leer(f pgx.Row) (dominio.Pago, error) {
	var p dominio.Pago
	var estado string
	var motivo *string
	var aprobarEn *time.Time
	if err := f.Scan(&p.PagoID, &p.OrdenID, &p.ReservaID, &p.MontoCentavos, &p.Moneda, &estado, &motivo,
		&aprobarEn, &p.CreadoEn); err != nil {
		return dominio.Pago{}, err
	}
	p.Estado = dominio.EstadoPago(estado)
	if motivo != nil {
		p.Motivo = dominio.MotivoRechazo(*motivo)
	}
	if aprobarEn != nil {
		p.AprobarEn = aprobarEn.UTC()
	}
	p.CreadoEn = p.CreadoEn.UTC()
	return p, p.Validar()
}

func textoONulo(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}

func horaONula(t time.Time) *time.Time {
	if t.IsZero() {
		return nil
	}
	return &t
}
