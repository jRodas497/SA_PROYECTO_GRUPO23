package postgres

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
)

// Reglas nuevas de la Fase 2: el contrato pide UNAVAILABLE/BASE_NO_DISPONIBLE con la base caída, y esa respuesta sí
// cuenta como falla para el circuit breaker.

// puertoCerrado devuelve una dirección local en la que nadie escucha.
func puertoCerrado(t *testing.T) string {
	t.Helper()
	escucha, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer escucha.Close()
	return escucha.Addr().String()
}

func TestSinServidorTodasLasOperacionesDanBaseNoDisponible(t *testing.T) {
	pool, err := pgxpool.New(context.Background(), "postgres://pagos@"+puertoCerrado(t)+"/pagos?sslmode=disable")
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	almacen, ctx := NuevoAlmacen(pool), context.Background()

	_, _, errBuscar := almacen.BuscarPorOrden(ctx, uuid.New())
	_, errPendientes := almacen.PendientesPorAprobar(ctx, time.Now(), 10)
	errTransaccion := almacen.Transaccion(ctx, func(aplicacion.Unidad) error { return nil })
	errPing := almacen.Ping(ctx)

	for nombre, err := range map[string]error{"BuscarPorOrden": errBuscar, "PendientesPorAprobar": errPendientes,
		"Transaccion": errTransaccion, "Ping": errPing} {
		if !errors.Is(err, aplicacion.ErrBaseNoDisponible) {
			t.Errorf("%s: %v; se esperaba ErrBaseNoDisponible", nombre, err)
		}
	}
}

func TestSiPostgreSQLCortaLaConexionEsBaseNoDisponible(t *testing.T) {
	almacen, _ := almacenNuevo(t)
	ctx := context.Background()

	err := almacen.Transaccion(ctx, func(u aplicacion.Unidad) error {
		// Lo mismo que ve el servicio cuando el pod de PostgreSQL se apaga a mitad de una transacción
		_, err := u.(unidad).db.Exec(ctx, "SELECT pg_terminate_backend(pg_backend_pid())")
		return err
	})

	if !errors.Is(err, aplicacion.ErrBaseNoDisponible) {
		t.Fatalf("%v; se esperaba ErrBaseNoDisponible", err)
	}
	if err := almacen.Ping(ctx); err != nil {
		t.Fatalf("el pool no se recuperó después del corte: %v", err)
	}
}

// servidorMudo acepta conexiones y nunca contesta, como una base colgada o detrás de una red que pierde paquetes.
func servidorMudo(t *testing.T) string {
	t.Helper()
	escucha, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = escucha.Close() })
	return escucha.Addr().String()
}

func TestElPlazoDelLlamadorNoSeConfundeConBaseCaida(t *testing.T) {
	pool, err := pgxpool.New(context.Background(), "postgres://pagos@"+servidorMudo(t)+"/pagos?sslmode=disable")
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	ctx, cancelar := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancelar()

	_, _, err = NuevoAlmacen(pool).BuscarPorOrden(ctx, uuid.New())

	// El llamador se quedó sin plazo: la respuesta es DEADLINE_EXCEEDED, no UNAVAILABLE
	if errors.Is(err, aplicacion.ErrBaseNoDisponible) || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("%v; se esperaba DeadlineExceeded sin ErrBaseNoDisponible", err)
	}
}

func TestElPlazoDeConexionPropioSiEsBaseCaida(t *testing.T) {
	// connect_timeout vence antes que el plazo del llamador: aquí la que no contesta es la base
	pool, err := pgxpool.New(context.Background(),
		"postgres://pagos@"+servidorMudo(t)+"/pagos?sslmode=disable&connect_timeout=1")
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()

	if err := NuevoAlmacen(pool).Ping(context.Background()); !errors.Is(err, aplicacion.ErrBaseNoDisponible) {
		t.Fatalf("%v; se esperaba ErrBaseNoDisponible", err)
	}
}

func TestLosErroresDeNegocioYDeSQLNoSonBaseCaida(t *testing.T) {
	almacen, _ := almacenNuevo(t)
	ctx := context.Background()

	negocio := almacen.Transaccion(ctx, func(aplicacion.Unidad) error {
		return dominio.Fallo(dominio.CobroDistinto, "otro monto")
	})
	sql := almacen.Transaccion(ctx, func(u aplicacion.Unidad) error {
		_, err := u.(unidad).db.Exec(ctx, "SELECT * FROM pagos.no_existe")
		return err
	})

	if razon, _ := dominio.RazonDe(negocio); razon != dominio.CobroDistinto {
		t.Errorf("error de negocio: %v; se esperaba COBRO_DISTINTO", negocio)
	}
	if sql == nil || errors.Is(sql, aplicacion.ErrBaseNoDisponible) {
		t.Errorf("error de SQL: %v; se esperaba un error que no sea ErrBaseNoDisponible", sql)
	}
}
