package postgres

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"flag"
	"fmt"
	"os"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	tcpostgres "github.com/testcontainers/testcontainers-go/modules/postgres"
)

// Las pruebas de este paquete usan un PostgreSQL real, de la misma versión que el compose de la Fase 1.
//   - Con PAGOS_BD_PRUEBA (una URL de conexión) usan esa base; así corren en un agente de Jenkins con un contenedor
//     PostgreSQL al lado, sin Docker dentro del pod.
//   - Sin esa variable levantan un contenedor con Testcontainers.
//   - Con `go test -short` se omiten.
//
// Cada prueba crea su propia base y la borra al terminar, así que no comparten datos.

const imagenPostgres = "postgres:18.7-alpine"

var urlAdmin string

func TestMain(m *testing.M) {
	flag.Parse()
	if testing.Short() {
		os.Exit(m.Run())
	}
	urlAdmin = os.Getenv("PAGOS_BD_PRUEBA")
	terminar := func() {}
	if urlAdmin == "" {
		ctx := context.Background()
		contenedor, err := tcpostgres.Run(ctx, imagenPostgres,
			tcpostgres.WithDatabase("pagos"), tcpostgres.WithUsername("pagos"), tcpostgres.WithPassword("pagos"),
			tcpostgres.BasicWaitStrategies())
		if err != nil {
			fmt.Fprintln(os.Stderr, "no se pudo iniciar PostgreSQL de prueba:", err)
			os.Exit(1)
		}
		terminar = func() { _ = contenedor.Terminate(ctx) }
		urlAdmin, err = contenedor.ConnectionString(ctx, "sslmode=disable")
		if err != nil {
			terminar()
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	}
	codigo := m.Run()
	terminar()
	os.Exit(codigo)
}

// baseNueva crea una base vacía para la prueba y devuelve un pool conectado a ella.
func baseNueva(t *testing.T) *pgxpool.Pool {
	t.Helper()
	if testing.Short() {
		t.Skip("prueba de integración con PostgreSQL: se omite con -short")
	}
	ctx := context.Background()
	admin, err := pgx.Connect(ctx, urlAdmin)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close(ctx)
	sufijo := make([]byte, 6)
	_, _ = rand.Read(sufijo)
	nombre := "prueba_" + hex.EncodeToString(sufijo)
	if _, err := admin.Exec(ctx, "CREATE DATABASE "+nombre); err != nil {
		t.Fatal(err)
	}

	config, err := pgxpool.ParseConfig(urlAdmin)
	if err != nil {
		t.Fatal(err)
	}
	config.ConnConfig.Database = nombre
	pool, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		pool.Close()
		if admin, err := pgx.Connect(ctx, urlAdmin); err == nil {
			_, _ = admin.Exec(ctx, "DROP DATABASE IF EXISTS "+nombre+" WITH (FORCE)")
			_ = admin.Close(ctx)
		}
	})
	return pool
}

// migrada es una base nueva con las migraciones aplicadas.
func migrada(t *testing.T) *pgxpool.Pool {
	t.Helper()
	pool := baseNueva(t)
	if err := Migrar(context.Background(), pool); err != nil {
		t.Fatalf("Migrar: %v", err)
	}
	return pool
}
