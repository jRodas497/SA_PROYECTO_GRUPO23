package servidor

import (
	"context"
	"log/slog"
	"time"

	"google.golang.org/grpc/health"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"

	pb "ticketera/pagos/gen/ticketerav1"
)

// ServicioDePagos es el nombre que usa la sonda de readiness: grpc: {port: 9090, service: ticketera.v1.PagosService}.
var ServicioDePagos = pb.PagosService_ServiceDesc.ServiceName

// Salud separa dos preguntas de grpc.health.v1:
//   - "" (liveness y startup): ¿el proceso vive? SERVING desde que arranca hasta que se apaga.
//   - ticketera.v1.PagosService (readiness): ¿puede cobrar? SERVING solo si la base responde.
//
// Si la base se cae, el pod sale de los endpoints pero no se reinicia: reiniciarlo no arregla la base, y todas las
// réplicas reiniciándose a la vez alargarían la caída.
type Salud struct {
	servidor *health.Server
	ping     func(context.Context) error
	registro *slog.Logger
}

// NuevaSalud empieza con el proceso vivo y Pagos sin atender, hasta el primer ping.
func NuevaSalud(ping func(context.Context) error, registro *slog.Logger) *Salud {
	s := &Salud{servidor: health.NewServer(), ping: ping, registro: registro}
	s.servidor.SetServingStatus(ServicioDePagos, healthpb.HealthCheckResponse_NOT_SERVING)
	return s
}

// Vigilar consulta la base al empezar y después cada intervalo, hasta que el contexto termine. La sonda de
// Kubernetes lee el último resultado, así que responde rápido aunque la base esté colgada.
func (s *Salud) Vigilar(ctx context.Context, intervalo time.Duration) {
	reloj := time.NewTicker(intervalo)
	defer reloj.Stop()
	disponible := false
	for primera := true; ; primera = false {
		err := s.pingConPlazo(ctx, intervalo)
		if ctx.Err() != nil {
			return
		}
		// La primera consulta siempre se registra: si la base ya estaba caída, el pod nunca llega a Ready y el
		// registro tiene que decir por qué
		if ahora := err == nil; ahora != disponible || primera {
			disponible = ahora
			s.cambiar(disponible, err)
		}
		select {
		case <-reloj.C:
		case <-ctx.Done():
			return
		}
	}
}

func (s *Salud) pingConPlazo(ctx context.Context, plazo time.Duration) error {
	ctx, cancelar := context.WithTimeout(ctx, plazo)
	defer cancelar()
	return s.ping(ctx)
}

func (s *Salud) cambiar(disponible bool, causa error) {
	if disponible {
		s.servidor.SetServingStatus(ServicioDePagos, healthpb.HealthCheckResponse_SERVING)
		s.registro.Info("La base responde: Pagos atiende", "modulo", "pagos")
		return
	}
	s.servidor.SetServingStatus(ServicioDePagos, healthpb.HealthCheckResponse_NOT_SERVING)
	s.registro.Error("La base no responde: Pagos deja de recibir tráfico", "modulo", "pagos", "causa", causa.Error())
}

// Apagar pone todo en NOT_SERVING para que el pod salga de los endpoints antes de cerrar las conexiones.
func (s *Salud) Apagar() {
	s.servidor.Shutdown()
}
