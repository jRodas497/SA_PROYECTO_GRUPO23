package postgres

import (
	"context"
	"sync"
	"testing"
)

func contarFilas(t *testing.T, consultar func() (int, error)) int {
	t.Helper()
	n, err := consultar()
	if err != nil {
		t.Fatal(err)
	}
	return n
}

func TestMigrarCreaLasTablasDeLaFase1(t *testing.T) {
	pool := migrada(t)
	ctx := context.Background()
	for _, tabla := range []string{"pagos.pagos", "pagos.outbox"} {
		var existe bool
		if err := pool.QueryRow(ctx, "SELECT to_regclass($1) IS NOT NULL", tabla).Scan(&existe); err != nil || !existe {
			t.Fatalf("falta la tabla %s (%v)", tabla, err)
		}
	}
}

func TestMigrarDosVecesNoRepiteNada(t *testing.T) {
	pool := migrada(t)
	ctx := context.Background()
	antes := contarFilas(t, func() (n int, err error) {
		return n, pool.QueryRow(ctx, "SELECT count(*) FROM pagos.migraciones").Scan(&n)
	})

	if err := Migrar(ctx, pool); err != nil {
		t.Fatalf("segunda migración: %v", err)
	}

	despues := contarFilas(t, func() (n int, err error) {
		return n, pool.QueryRow(ctx, "SELECT count(*) FROM pagos.migraciones").Scan(&n)
	})
	if antes == 0 || antes != despues {
		t.Fatalf("versiones aplicadas: %d antes y %d después", antes, despues)
	}
}

// Dos réplicas que arrancan a la vez: el candado (advisory lock) hace que una espere a la otra.
func TestVariasReplicasMigranALaVezSinChocar(t *testing.T) {
	pool := baseNueva(t)
	ctx := context.Background()
	var wg sync.WaitGroup
	errores := make(chan error, 5)
	for range 5 {
		wg.Go(func() { errores <- Migrar(ctx, pool) })
	}
	wg.Wait()
	close(errores)
	for err := range errores {
		if err != nil {
			t.Fatalf("una réplica falló al migrar: %v", err)
		}
	}
	versiones := contarFilas(t, func() (n int, err error) {
		return n, pool.QueryRow(ctx, "SELECT count(*) FROM pagos.migraciones").Scan(&n)
	})
	archivos, err := archivosDeMigracion()
	if err != nil {
		t.Fatal(err)
	}
	if versiones != len(archivos) {
		t.Fatalf("%d versiones registradas para %d archivos", versiones, len(archivos))
	}
}
