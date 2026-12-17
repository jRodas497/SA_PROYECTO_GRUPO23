package servidor

import (
	"context"
	"errors"
	"log/slog"
	"strings"
	"time"

	"google.golang.org/genproto/googleapis/rpc/code"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	"ticketera/pagos/internal/correlacion"
)

const prefijoDeSalud = "grpc.health.v1."

// correlacionYRegistro equivale a InterceptorDeCorrelacion de la Fase 1: acepta o genera el x-correlation-id, lo deja
// en el contexto, lo devuelve en la respuesta y escribe una línea por llamada. Nunca registra la metadata ni los
// mensajes, así que no puede filtrar tokens.
func correlacionYRegistro(registro *slog.Logger) grpc.UnaryServerInterceptor {
	return func(ctx context.Context, peticion any, info *grpc.UnaryServerInfo, siguiente grpc.UnaryHandler) (any, error) {
		recibido := ""
		if valores := metadata.ValueFromIncomingContext(ctx, correlacion.Clave); len(valores) > 0 {
			recibido = valores[len(valores)-1]
		}
		id := correlacion.AceptarONuevo(recibido)
		ctx = correlacion.Con(ctx, id)
		// Solo falla si la respuesta ya empezó, y aquí todavía no
		_ = grpc.SetHeader(ctx, metadata.Pairs(correlacion.Clave, id))

		inicio := time.Now()
		respuesta, err := siguiente(ctx, peticion)

		operacion := strings.TrimPrefix(info.FullMethod, "/")
		codigo := status.Code(err)
		campos := []slog.Attr{
			slog.String("modulo", modulo(operacion)),
			slog.String("operacion", operacion),
			slog.String("resultado", nombreDe(codigo)),
			slog.Int64("duracionMs", time.Since(inicio).Milliseconds()),
			slog.String("correlationId", id),
		}
		nivel := nivelDe(operacion, codigo)
		var servicio *errorDeServicio
		if nivel == slog.LevelError && errors.As(err, &servicio) {
			campos = append(campos, slog.String("causa", servicio.causa.Error()))
		}
		registro.LogAttrs(ctx, nivel, "Llamada gRPC terminada", campos...)
		return respuesta, err
	}
}

// nivelDe usa los mismos niveles que el monolito: las consultas de salud van en DEBUG para no llenar el registro.
func nivelDe(operacion string, codigo codes.Code) slog.Level {
	if strings.HasPrefix(operacion, prefijoDeSalud) {
		return slog.LevelDebug
	}
	switch codigo {
	case codes.Internal, codes.Unknown, codes.Unavailable, codes.DataLoss, codes.DeadlineExceeded:
		return slog.LevelError
	}
	return slog.LevelInfo
}

// nombreDe da el nombre del código como en Java (NOT_FOUND). codes.Code.String() daría NotFound, y entonces una
// misma búsqueda en los registros no serviría para los dos servicios.
func nombreDe(codigo codes.Code) string {
	return code.Code(codigo).String()
}

// modulo es pagos para ticketera.v1.PagosService y plataforma para lo que no es de la aplicación.
func modulo(operacion string) string {
	resto, propio := strings.CutPrefix(operacion, "ticketera.v1.")
	if !propio {
		return "plataforma"
	}
	servicio, _, _ := strings.Cut(resto, "/")
	return strings.ToLower(strings.ReplaceAll(servicio, "Service", ""))
}
