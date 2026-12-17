package servidor

import (
	"context"
	"math/rand/v2"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	pb "ticketera/pagos/gen/ticketerav1"
)

// Pasarela configura la pasarela simulada lenta o con fallas, para probar plazos, reintentos y el circuit breaker
// del monolito. Con los valores en cero no hace nada.
type Pasarela struct {
	// Latencia es la espera antes de procesar (PAGOS_LATENCIA).
	Latencia time.Duration
	// FallasPorcentaje es qué porcentaje de llamadas falla, de 0 a 100 (PAGOS_FALLAS_PORCENTAJE).
	FallasPorcentaje int
	// Sorteo devuelve un entero en [0, n). Por defecto es aleatorio; las pruebas lo fijan.
	Sorteo func(n int) int
}

// simularPasarela afecta a CobrarOrden y RevertirPago, los métodos que hablarían con la pasarela real. ConsultarPago
// solo lee la base propia, y tiene que seguir disponible para reconciliar mientras la pasarela falla.
//
// La espera y la falla ocurren antes de tocar la base. Si el plazo vence durante la espera, el cobro no se hace.
func simularPasarela(p Pasarela, contarFalla func()) grpc.UnaryServerInterceptor {
	sorteo := p.Sorteo
	if sorteo == nil {
		sorteo = rand.IntN
	}
	falla := nuevoEstado(codes.Unavailable, fallaSimulada, "Falla simulada de la pasarela de pagos").Err()
	return func(ctx context.Context, peticion any, info *grpc.UnaryServerInfo, siguiente grpc.UnaryHandler) (any, error) {
		switch info.FullMethod {
		case pb.PagosService_CobrarOrden_FullMethodName, pb.PagosService_RevertirPago_FullMethodName:
		default:
			return siguiente(ctx, peticion)
		}
		if p.Latencia > 0 {
			select {
			case <-time.After(p.Latencia):
			case <-ctx.Done():
				return nil, status.FromContextError(ctx.Err()).Err()
			}
		}
		if p.FallasPorcentaje > 0 && sorteo(100) < p.FallasPorcentaje {
			contarFalla()
			return nil, falla
		}
		return siguiente(ctx, peticion)
	}
}
