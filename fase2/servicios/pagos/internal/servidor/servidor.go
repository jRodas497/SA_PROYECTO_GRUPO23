package servidor

import (
	"log/slog"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/google.golang.org/grpc/otelgrpc"
	"go.opentelemetry.io/contrib/instrumentation/google.golang.org/grpc/otelgrpc/filters"
	"google.golang.org/grpc"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/keepalive"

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
	// EdadDeConexion es cuánto vive una conexión antes de que el servidor pida renovarla; 0 es sin límite.
	EdadDeConexion time.Duration
}

// graciaDeConexion es lo que tienen las llamadas en curso para terminar en una conexión que se renueva.
const graciaDeConexion = 10 * time.Second

// Nuevo arma el servidor. El orden de los interceptores importa; el primero envuelve a los demás:
//
//  1. Métricas: mide todo, incluidos los rechazos y los pánicos.
//  2. Correlación y registro: cualquier respuesta lleva el id y deja su línea.
//  3. Errores: convierte errores y pánicos en estados del contrato, que los dos anteriores ya ven traducidos.
//  4. Límite: rechaza antes de gastar tiempo en la llamada.
//  5. Pasarela simulada: va dentro del límite, porque una llamada lenta ocupa un lugar.
//
// Antes que todos ellos, el StatsHandler abre el span de la llamada y continúa la traza del traceparent recibido. Las
// sondas de salud no crean spans.
func Nuevo(o Opciones) *grpc.Server {
	s := grpc.NewServer(grpc.StatsHandler(otelgrpc.NewServerHandler(
		otelgrpc.WithFilter(filters.Not(filters.HealthCheck())),
	)), grpc.KeepaliveParams(keepalive.ServerParameters{
		// Al renovar la conexión, el cliente vuelve a consultar el DNS y descubre las réplicas nuevas del HPA
		MaxConnectionAge: o.EdadDeConexion, MaxConnectionAgeGrace: graciaDeConexion,
	}), grpc.ChainUnaryInterceptor(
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
