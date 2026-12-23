package postgres

import (
	"context"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"ticketera/pagos/internal/relay"
)

// Son los valores de PendientesJdbc en la Fase 1. El prefijo separa las fallas que sí tienen un máximo de intentos, y
// tiene que ser el mismo para que las filas abandonadas que copie la migración (T11) sigan abandonadas.
const (
	largoDelError     = 500
	prefijoPermanente = "Error permanente: "
)

// pendiente espera el máximo de intentos en $1.
const pendiente = ` WHERE publicado_en IS NULL
	AND (intentos < $1 OR ultimo_error IS NULL OR ultimo_error NOT LIKE '` + prefijoPermanente + `%')`

// Outbox lee y marca pagos.outbox para el relay.
type Outbox struct {
	pool *pgxpool.Pool
}

var _ relay.Outbox = (*Outbox)(nil)

func NuevaOutbox(pool *pgxpool.Pool) *Outbox {
	return &Outbox{pool: pool}
}

// Resumir cuenta las filas pendientes y mide la antigüedad con el reloj de la base.
func (o *Outbox) Resumir(ctx context.Context, maximoIntentos int) (relay.Pendientes, error) {
	var cantidad int
	var segundos float64
	err := o.pool.QueryRow(ctx, `SELECT count(*), COALESCE(EXTRACT(EPOCH FROM now() - min(creado_en)), 0)::float8
		FROM pagos.outbox`+pendiente, maximoIntentos).Scan(&cantidad, &segundos)
	return relay.Pendientes{Cantidad: cantidad, MasAntiguo: time.Duration(segundos * float64(time.Second))}, traducir(err)
}

func (o *Outbox) EnLote(ctx context.Context, trabajo func(relay.Lote) error) error {
	return traducir(pgx.BeginFunc(ctx, o.pool, func(tx pgx.Tx) error { return trabajo(lote{tx}) }))
}

type lote struct{ tx pgx.Tx }

// Bloquear usa FOR UPDATE SKIP LOCKED: cada réplica toma filas distintas sin esperar a la otra. Un evento puede no tener
// traza: los de antes de la migración 0002 y los que copia el corte.
func (l lote) Bloquear(ctx context.Context, limite, maximoIntentos int) ([]relay.Evento, error) {
	filas, err := l.tx.Query(ctx, `SELECT id, tipo_evento, topico, clave, payload::text, COALESCE(correlation_id, ''),
			COALESCE((SELECT traceparent FROM pagos.outbox_trazas WHERE evento_id = id), '')
		FROM pagos.outbox`+pendiente+` ORDER BY creado_en, id LIMIT $2 FOR UPDATE SKIP LOCKED`, maximoIntentos, limite)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(filas, func(f pgx.CollectableRow) (relay.Evento, error) {
		var e relay.Evento
		err := f.Scan(&e.ID, &e.Tipo, &e.Topico, &e.Clave, &e.Contenido, &e.Correlacion, &e.Traza)
		return e, err
	})
}

func (l lote) Publicado(ctx context.Context, id uuid.UUID) error {
	_, err := l.tx.Exec(ctx, "UPDATE pagos.outbox SET publicado_en = clock_timestamp(), ultimo_error = NULL WHERE id = $1", id)
	if err != nil {
		return err
	}
	_, err = l.tx.Exec(ctx, "DELETE FROM pagos.outbox_trazas WHERE evento_id = $1", id)
	return err
}

func (l lote) FallaTransitoria(ctx context.Context, id uuid.UUID, causa string) error {
	_, err := l.anotar(ctx, id, causa)
	return err
}

func (l lote) FallaPermanente(ctx context.Context, id uuid.UUID, causa string) (int, error) {
	return l.anotar(ctx, id, prefijoPermanente+causa)
}

func (l lote) anotar(ctx context.Context, id uuid.UUID, causa string) (intentos int, err error) {
	if letras := []rune(causa); len(letras) > largoDelError {
		causa = string(letras[:largoDelError])
	}
	err = l.tx.QueryRow(ctx, `UPDATE pagos.outbox SET intentos = intentos + 1, ultimo_error = $1 WHERE id = $2
		RETURNING intentos`, causa, id).Scan(&intentos)
	return intentos, err
}
