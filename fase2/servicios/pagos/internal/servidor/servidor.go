package servidor

import (
	"log/slog"

	"google.golang.org/grpc"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"

	pb "ticketera/pagos/gen/ticketerav1"
	"ticketera/pagos/internal/metricas"
)

// Opciones es todo lo que necesita el servidor gRPC de Pagos.
type Opciones struct {
	Casos    Casos
	Salud    *Salud
	Metricas *metricas.Metricas
	Registro *slog.Logger
	// MaxConcurrencia es cuántas llamadas atiende a la vez cada réplica (PAGOS_MAX_CONCURRENCIA).
	MaxConcurrencia int
	Pasarela        Pasarela
}

// Nuevo arma el servidor. El orden de los interceptores importa; el primero envuelve a los demás:
//
//  1. Métricas: mide todo, incluidos los rechazos y los pánicos.
//  2. Correlación y registro: cualquier respuesta lleva el id y deja su línea.
//  3. Errores: convierte errores y pánicos en estados del contrato, que los dos anteriores ya ven traducidos.
//  4. Límite: rechaza antes de gastar tiempo en la llamada.
//  5. Pasarela simulada: va dentro del límite, porque una llamada lenta ocupa un lugar.
func Nuevo(o Opciones) *grpc.Server {
	s := grpc.NewServer(grpc.ChainUnaryInterceptor(
		o.Metricas.RPC.UnaryServerInterceptor(),
		correlacionYRegistro(o.Registro),
		traducirErrores,
		limitarConcurrencia(o.MaxConcurrencia),
		simularPasarela(o.Pasarela, o.Metricas.FallaSimulada),
	))
	pb.RegisterPagosServiceServer(s, NuevoServicio(o.Casos, o.Metricas))
	healthpb.RegisterHealthServer(s, o.Salud.servidor)
	// Crea las series RED en cero para que rate() vea también la primera llamada
	o.Metricas.RPC.InitializeMetrics(s)
	return s
}
