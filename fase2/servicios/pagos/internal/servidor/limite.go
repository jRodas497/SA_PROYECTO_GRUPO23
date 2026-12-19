package servidor

import (
	"context"
	"strings"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
)

// limitarConcurrencia atiende como máximo `maximo` llamadas a la vez y rechaza el resto de inmediato con
// RESOURCE_EXHAUSTED. Es backpressure en la entrada: con Pagos lento, una cola sin límite acumularía llamadas cuyo
// plazo ya venció y terminaría por agotar la memoria. La salud no cuenta ni se rechaza.
func limitarConcurrencia(maximo int) grpc.UnaryServerInterceptor {
	lugares := make(chan struct{}, maximo)
	saturado := nuevoEstado(codes.ResourceExhausted, pagosSaturado, "Pagos llegó a su límite de llamadas simultáneas").Err()
	return func(ctx context.Context, peticion any, info *grpc.UnaryServerInfo, siguiente grpc.UnaryHandler) (any, error) {
		if !esDePagos(info) {
			return siguiente(ctx, peticion)
		}
		select {
		case lugares <- struct{}{}:
			defer func() { <-lugares }()
			return siguiente(ctx, peticion)
		default:
			return nil, saturado
		}
	}
}

func esDePagos(info *grpc.UnaryServerInfo) bool {
	return strings.HasPrefix(info.FullMethod, "/"+ServicioDePagos+"/")
}
