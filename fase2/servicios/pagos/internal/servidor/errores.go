package servidor

import (
	"context"
	"errors"
	"fmt"
	"runtime/debug"

	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
)

// dominioDeErrores es el domain de todos los ErrorInfo de la plataforma, igual que ErroresGrpc en el monolito.
const dominioDeErrores = "ticketera.v1"

// Razones que no son reglas de negocio; las de negocio están en dominio.Razon.
const (
	baseNoDisponible = "BASE_NO_DISPONIBLE"
	errorInterno     = "ERROR_INTERNO"
	fallaSimulada    = "FALLA_SIMULADA"
	pagosSaturado    = "PAGOS_SATURADO"
)

// codigoDe es el código gRPC de cada razón de negocio. Una razón que no está aquí sale como INTERNAL.
var codigoDe = map[dominio.Razon]codes.Code{
	dominio.ArgumentoInvalido: codes.InvalidArgument,
	dominio.PagoNoEncontrado:  codes.NotFound,
	dominio.CobroDistinto:     codes.FailedPrecondition,
}

// nuevoEstado arma un google.rpc.Status con su ErrorInfo.
func nuevoEstado(codigo codes.Code, razon, mensaje string) *status.Status {
	base := status.New(codigo, mensaje)
	estado, err := base.WithDetails(&errdetails.ErrorInfo{Domain: dominioDeErrores, Reason: razon})
	if err != nil {
		return base
	}
	return estado
}

// errorDeServicio es lo que sale hacia gRPC. El cliente ve solo el estado; la causa queda para el registro.
type errorDeServicio struct {
	estado *status.Status
	causa  error
}

func (e *errorDeServicio) Error() string              { return e.causa.Error() }
func (e *errorDeServicio) Unwrap() error              { return e.causa }
func (e *errorDeServicio) GRPCStatus() *status.Status { return e.estado }

// aEstado traduce un error a la tabla de la sección 4 del contrato.
func aEstado(err error) *status.Status {
	if propio, ok := err.(interface{ GRPCStatus() *status.Status }); ok {
		return propio.GRPCStatus() // límite y simulador ya devuelven su estado
	}
	var negocio *dominio.Error
	if errors.As(err, &negocio) {
		if codigo, ok := codigoDe[negocio.Razon]; ok {
			return nuevoEstado(codigo, string(negocio.Razon), negocio.Mensaje)
		}
	}
	switch {
	case errors.Is(err, aplicacion.ErrBaseNoDisponible):
		// Va antes que el plazo: el error de conexión de pgx puede envolver un DeadlineExceeded propio
		return nuevoEstado(codes.Unavailable, baseNoDisponible, "La base de Pagos no está disponible")
	case errors.Is(err, context.DeadlineExceeded), errors.Is(err, context.Canceled):
		return status.FromContextError(err)
	}
	return nuevoEstado(codes.Internal, errorInterno, "Ocurrió un error interno")
}

// traducirErrores convierte cualquier error, o un pánico, en un estado del contrato. Sin este interceptor, un error
// de Go saldría como UNKNOWN con su texto a la vista, y un pánico terminaría el proceso con todas sus llamadas.
func traducirErrores(ctx context.Context, peticion any, _ *grpc.UnaryServerInfo,
	siguiente grpc.UnaryHandler) (respuesta any, err error) {
	defer func() {
		if p := recover(); p != nil {
			err = fmt.Errorf("pánico: %v\n%s", p, debug.Stack())
		}
		if err != nil {
			respuesta, err = nil, &errorDeServicio{estado: aEstado(err), causa: err}
		}
	}()
	return siguiente(ctx, peticion)
}
