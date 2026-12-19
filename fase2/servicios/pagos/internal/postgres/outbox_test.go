package postgres

import (
	"context"
	"errors"
	"slices"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/relay"
)

const maximoIntentos = 2

// sembrarOutbox inserta filas creadas con un segundo de diferencia y devuelve sus ids, de la más antigua a la más nueva.
func sembrarOutbox(t *testing.T, pool *pgxpool.Pool, cantidad int) []uuid.UUID {
	t.Helper()
	ids := make([]uuid.UUID, cantidad)
	for i := range ids {
		ids[i] = uuid.New()
		if _, err := pool.Exec(t.Context(), `INSERT INTO pagos.outbox
			(id, tipo_evento, topico, clave, payload, correlation_id, creado_en)
			VALUES ($1, 'PagoAprobado', 'pago-aprobado', $2, '{"moneda": "GTQ"}', 'compra-1', now() - $3 * interval '1 second')`,
			ids[i], "reserva-"+ids[i].String(), cantidad-i); err != nil {
			t.Fatal(err)
		}
	}
	return ids
}

func idsDe(eventos []relay.Evento) []uuid.UUID {
	var ids []uuid.UUID
	for _, e := range eventos {
		ids = append(ids, e.ID)
	}
	return ids
}

func enLote(t *testing.T, o *Outbox, trabajo func(relay.Lote) error) {
	t.Helper()
	if err := o.EnLote(t.Context(), trabajo); err != nil {
		t.Fatal(err)
	}
}

func cantidadPendiente(t *testing.T, o *Outbox) int {
	t.Helper()
	p, err := o.Resumir(t.Context(), maximoIntentos)
	if err != nil {
		t.Fatal(err)
	}
	return p.Cantidad
}

func TestBloquearEntregaLasFilasMasAntiguasConTodosSusDatos(t *testing.T) {
	pool := migrada(t)
	ids, outbox := sembrarOutbox(t, pool, 3), NuevaOutbox(pool)
	enLote(t, outbox, func(l relay.Lote) error {
		eventos, err := l.Bloquear(t.Context(), 2, maximoIntentos)
		if err != nil {
			return err
		}
		if !slices.Equal(idsDe(eventos), ids[:2]) {
			t.Errorf("filas %v, se esperaba %v", idsDe(eventos), ids[:2])
		}
		e := eventos[0]
		if e.Tipo != "PagoAprobado" || e.Topico != "pago-aprobado" || e.Clave != "reserva-"+ids[0].String() ||
			string(e.Contenido) != `{"moneda": "GTQ"}` || e.Correlacion != "compra-1" {
			t.Errorf("evento leído: %+v (%s)", e, e.Contenido)
		}
		return nil
	})
}

// Dos réplicas publican a la vez sin tomar la misma fila ni esperarse.
func TestDosReplicasNoTomanLaMismaFila(t *testing.T) {
	pool := migrada(t)
	ids, outbox := sembrarOutbox(t, pool, 4), NuevaOutbox(pool)
	enLote(t, outbox, func(una relay.Lote) error {
		primeras, err := una.Bloquear(t.Context(), 2, maximoIntentos)
		if err != nil {
			return err
		}
		ctx, cancelar := context.WithTimeout(t.Context(), 5*time.Second)
		defer cancelar()
		return outbox.EnLote(ctx, func(otra relay.Lote) error {
			segundas, err := otra.Bloquear(ctx, 10, maximoIntentos)
			if !slices.Equal(idsDe(primeras), ids[:2]) || !slices.Equal(idsDe(segundas), ids[2:]) {
				t.Errorf("una tomó %v y la otra %v", idsDe(primeras), idsDe(segundas))
			}
			return err
		})
	})
}

func TestLasMarcasQuitanLaFilaDePendientes(t *testing.T) {
	pool := migrada(t)
	ids, outbox := sembrarOutbox(t, pool, 3), NuevaOutbox(pool)
	resumen, err := outbox.Resumir(t.Context(), maximoIntentos)
	if err != nil || resumen.Cantidad != 3 || resumen.MasAntiguo < 3*time.Second || resumen.MasAntiguo > time.Minute {
		t.Fatalf("resumen %+v, %v", resumen, err)
	}

	enLote(t, outbox, func(l relay.Lote) error { return l.Publicado(t.Context(), ids[0]) })
	if n := cantidadPendiente(t, outbox); n != 2 {
		t.Fatalf("%d pendientes después de publicar una", n)
	}

	// Una falla transitoria nunca saca la fila de pendientes; una permanente, al llegar al máximo
	for i := range maximoIntentos {
		enLote(t, outbox, func(l relay.Lote) error {
			if err := l.FallaTransitoria(t.Context(), ids[1], "kafka no responde"); err != nil {
				return err
			}
			intentos, err := l.FallaPermanente(t.Context(), ids[2], "falta un campo")
			if intentos != i+1 {
				t.Errorf("intentos = %d, se esperaba %d", intentos, i+1)
			}
			return err
		})
	}
	if n := cantidadPendiente(t, outbox); n != 1 {
		t.Fatalf("%d pendientes; solo debía quedar la de falla transitoria", n)
	}
	enLote(t, outbox, func(l relay.Lote) error {
		eventos, err := l.Bloquear(t.Context(), 10, maximoIntentos)
		if !slices.Equal(idsDe(eventos), ids[1:2]) {
			t.Errorf("pendientes %v", idsDe(eventos))
		}
		return err
	})

	// El prefijo es el de la Fase 1: las filas abandonadas que copie T11 siguen abandonadas
	var causa string
	if err := pool.QueryRow(t.Context(), "SELECT ultimo_error FROM pagos.outbox WHERE id = $1", ids[2]).Scan(&causa); err != nil ||
		causa != "Error permanente: falta un campo" {
		t.Fatalf("ultimo_error = %q, %v", causa, err)
	}
}

func TestPublicarLimpiaElUltimoError(t *testing.T) {
	pool := migrada(t)
	ids, outbox := sembrarOutbox(t, pool, 1), NuevaOutbox(pool)
	enLote(t, outbox, func(l relay.Lote) error { return l.FallaTransitoria(t.Context(), ids[0], "x") })
	enLote(t, outbox, func(l relay.Lote) error { return l.Publicado(t.Context(), ids[0]) })
	var limpia bool
	if err := pool.QueryRow(t.Context(), `SELECT publicado_en IS NOT NULL AND ultimo_error IS NULL AND intentos = 1
		FROM pagos.outbox WHERE id = $1`, ids[0]).Scan(&limpia); err != nil || !limpia {
		t.Fatalf("fila publicada: limpia=%v, %v", limpia, err)
	}
}

func TestUnErrorLargoSeRecortaSinPartirCaracteres(t *testing.T) {
	pool := migrada(t)
	ids, outbox := sembrarOutbox(t, pool, 1), NuevaOutbox(pool)
	enLote(t, outbox, func(l relay.Lote) error {
		return l.FallaTransitoria(t.Context(), ids[0], strings.Repeat("ñ", 800))
	})
	var causa string
	if err := pool.QueryRow(t.Context(), "SELECT ultimo_error FROM pagos.outbox").Scan(&causa); err != nil ||
		utf8.RuneCountInString(causa) != 500 {
		t.Fatalf("%d caracteres, %v", utf8.RuneCountInString(causa), err)
	}
}

func TestSiElLoteFallaSeDeshacenLasMarcas(t *testing.T) {
	pool := migrada(t)
	ids, outbox := sembrarOutbox(t, pool, 1), NuevaOutbox(pool)
	falla := errors.New("algo salió mal")
	err := outbox.EnLote(t.Context(), func(l relay.Lote) error {
		if err := l.Publicado(t.Context(), ids[0]); err != nil {
			return err
		}
		return falla
	})
	if !errors.Is(err, falla) {
		t.Fatalf("error = %v", err)
	}
	if n := cantidadPendiente(t, outbox); n != 1 {
		t.Fatalf("%d pendientes; la marca debía deshacerse", n)
	}
}

func TestLaOutboxTambienDistingueLaBaseCaida(t *testing.T) {
	pool, err := pgxpool.New(t.Context(), "postgres://pagos:pagos@127.0.0.1:1/pagos?connect_timeout=2")
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	outbox := NuevaOutbox(pool)
	if _, err := outbox.Resumir(t.Context(), maximoIntentos); !errors.Is(err, aplicacion.ErrBaseNoDisponible) {
		t.Errorf("Resumir: %v", err)
	}
	if err := outbox.EnLote(t.Context(), func(relay.Lote) error { return nil }); !errors.Is(err, aplicacion.ErrBaseNoDisponible) {
		t.Errorf("EnLote: %v", err)
	}
	if err := Migrar(t.Context(), pool); !errors.Is(err, aplicacion.ErrBaseNoDisponible) {
		t.Errorf("Migrar: %v", err)
	}
}
