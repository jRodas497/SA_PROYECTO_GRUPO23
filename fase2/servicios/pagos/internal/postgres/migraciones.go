// Package postgres guarda los pagos y la Outbox en la base propia de Pagos, con pgx.
package postgres

import (
	"context"
	"embed"
	"fmt"
	"io/fs"
	"sort"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed migraciones/*.sql
var migraciones embed.FS

// candadoDeMigracion es la llave del advisory lock de PostgreSQL. Cualquier número sirve mientras sea el mismo en
// todas las réplicas y no lo use otro proceso de la base.
const candadoDeMigracion int64 = 7_310_001

func archivosDeMigracion() ([]string, error) {
	entradas, err := fs.Glob(migraciones, "migraciones/*.sql")
	if err != nil {
		return nil, err
	}
	sort.Strings(entradas)
	return entradas, nil
}

// Migrar aplica, en orden, las migraciones que falten. Todo ocurre en una transacción que empieza tomando un
// advisory lock: si dos réplicas arrancan a la vez, la segunda espera a que la primera termine y después ya no
// encuentra nada pendiente. Como el DDL de PostgreSQL es transaccional, una migración que falla no deja nada a
// medias. Si la base no responde, el error es aplicacion.ErrBaseNoDisponible y se puede volver a intentar.
func Migrar(ctx context.Context, pool *pgxpool.Pool) error {
	archivos, err := archivosDeMigracion()
	if err != nil {
		return err
	}
	return traducir(pgx.BeginFunc(ctx, pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock($1)", candadoDeMigracion); err != nil {
			return fmt.Errorf("tomar el candado de migración: %w", err)
		}
		if _, err := tx.Exec(ctx, `CREATE SCHEMA IF NOT EXISTS pagos;
			CREATE TABLE IF NOT EXISTS pagos.migraciones (
				version     text        PRIMARY KEY,
				aplicada_en timestamptz NOT NULL DEFAULT now()
			)`); err != nil {
			return fmt.Errorf("crear la tabla de migraciones: %w", err)
		}
		for _, archivo := range archivos {
			var aplicada bool
			if err := tx.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM pagos.migraciones WHERE version = $1)",
				archivo).Scan(&aplicada); err != nil {
				return err
			}
			if aplicada {
				continue
			}
			sql, err := migraciones.ReadFile(archivo)
			if err != nil {
				return err
			}
			// Sin argumentos, pgx usa el protocolo simple, que acepta varias sentencias en un solo Exec
			if _, err := tx.Exec(ctx, string(sql)); err != nil {
				return fmt.Errorf("aplicar %s: %w", archivo, err)
			}
			if _, err := tx.Exec(ctx, "INSERT INTO pagos.migraciones (version) VALUES ($1)", archivo); err != nil {
				return err
			}
		}
		return nil
	}))
}
