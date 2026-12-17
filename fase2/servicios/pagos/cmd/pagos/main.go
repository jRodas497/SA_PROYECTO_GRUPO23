// Comando pagos es el servicio de Pagos de la Fase 2. Se configura solo con variables de entorno (ver README.md).
package main

import (
	"context"
	"fmt"
	"log/slog"
	"net"
	"os"
	"os/signal"
	"syscall"

	"ticketera/pagos/internal/arranque"
	"ticketera/pagos/internal/configuracion"
)

func main() {
	registro := arranque.NuevoRegistro(os.Stdout)
	if err := ejecutar(registro); err != nil {
		registro.Error("Pagos termina con error", "modulo", "pagos", "causa", err.Error())
		os.Exit(1)
	}
}

func ejecutar(registro *slog.Logger) error {
	ctx, parar := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer parar()
	c, err := configuracion.Leer(os.Getenv)
	if err != nil {
		return fmt.Errorf("configuración: %w", err)
	}
	var escuchas arranque.Escuchas
	if escuchas.GRPC, err = net.Listen("tcp", fmt.Sprintf(":%d", c.PuertoGRPC)); err != nil {
		return err
	}
	if escuchas.Metricas, err = net.Listen("tcp", fmt.Sprintf(":%d", c.PuertoMetricas)); err != nil {
		return err
	}
	return arranque.Ejecutar(ctx, c, escuchas, registro)
}
