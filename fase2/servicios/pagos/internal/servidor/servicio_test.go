package servidor

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"testing"

	"github.com/google/uuid"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	pb "ticketera/pagos/gen/ticketerav1"
	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
	"ticketera/pagos/internal/metricas"
)

func clienteDe(t *testing.T, c *casosFalsos) pb.PagosServiceClient {
	t.Helper()
	s := grpc.NewServer(grpc.ChainUnaryInterceptor(traducirErrores))
	pb.RegisterPagosServiceServer(s, NuevoServicio(c.casos(), metricas.Nuevas()))
	return pb.NewPagosServiceClient(conectar(t, s))
}

func TestCobrarPasaLaSolicitudYDevuelveElPago(t *testing.T) {
	peticion := solicitudValida()
	orden := uuid.MustParse(peticion.OrdenId)
	pago := pagoDe(orden, dominio.Rechazado, dominio.FondosInsuficientes)
	var recibida aplicacion.SolicitudDeCobro
	cliente := clienteDe(t, &casosFalsos{
		cobrar: func(_ context.Context, s aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error) {
			recibida = s
			return aplicacion.ResultadoCobro{Pago: pago, Creado: true}, nil
		}})

	respuesta, err := cliente.CobrarOrden(conPlazo(t), peticion)
	if err != nil {
		t.Fatal(err)
	}

	if esperada := (aplicacion.SolicitudDeCobro{OrdenID: orden, ReservaID: uuid.MustParse(peticion.ReservaId),
		MontoCentavos: 45_000, Moneda: "GTQ"}); recibida != esperada {
		t.Errorf("solicitud %+v; se esperaba %+v", recibida, esperada)
	}
	if esperado := (&pb.CobrarOrdenResponse{Creado: true, Pago: &pb.Pago{PagoId: pago.PagoID.String(),
		OrdenId: orden.String(), ReservaId: pago.ReservaID.String(),
		Monto: &pb.Dinero{Moneda: "GTQ", Centavos: 45_000}, Estado: pb.EstadoPago_ESTADO_PAGO_RECHAZADO,
		Motivo:   pb.MotivoRechazo_MOTIVO_RECHAZO_FONDOS_INSUFICIENTES,
		CreadoEn: timestamppb.New(creado)}}); !proto.Equal(respuesta, esperado) {
		t.Errorf("respuesta %v; se esperaba %v", respuesta, esperado)
	}
}

func TestCadaEstadoYMotivoTieneSuValorEnElContrato(t *testing.T) {
	for _, caso := range []struct {
		estado dominio.EstadoPago
		motivo dominio.MotivoRechazo
		pb     pb.EstadoPago
		pbMot  pb.MotivoRechazo
	}{
		{dominio.Pendiente, dominio.SinMotivo, pb.EstadoPago_ESTADO_PAGO_PENDIENTE, pb.MotivoRechazo_MOTIVO_RECHAZO_NO_ESPECIFICADO},
		{dominio.Aprobado, dominio.SinMotivo, pb.EstadoPago_ESTADO_PAGO_APROBADO, pb.MotivoRechazo_MOTIVO_RECHAZO_NO_ESPECIFICADO},
		{dominio.Revertido, dominio.SinMotivo, pb.EstadoPago_ESTADO_PAGO_REVERTIDO, pb.MotivoRechazo_MOTIVO_RECHAZO_NO_ESPECIFICADO},
		{dominio.Rechazado, dominio.TarjetaRechazada, pb.EstadoPago_ESTADO_PAGO_RECHAZADO, pb.MotivoRechazo_MOTIVO_RECHAZO_TARJETA_RECHAZADA},
		{dominio.Rechazado, dominio.FondosInsuficientes, pb.EstadoPago_ESTADO_PAGO_RECHAZADO, pb.MotivoRechazo_MOTIVO_RECHAZO_FONDOS_INSUFICIENTES},
	} {
		mensaje := aMensaje(pagoDe(uuid.New(), caso.estado, caso.motivo))
		if mensaje.Estado != caso.pb || mensaje.Motivo != caso.pbMot {
			t.Errorf("%s/%s salió como %s/%s", caso.estado, caso.motivo, mensaje.Estado, mensaje.Motivo)
		}
	}
}

func TestLosArgumentosInvalidosNoLleganAlCasoDeUso(t *testing.T) {
	cliente := clienteDe(t, &casosFalsos{}) // sin funciones: si el caso de uso se llama, la respuesta es INTERNAL
	for nombre, cambiar := range map[string]func(*pb.CobrarOrdenRequest){
		"orden vacía":            func(p *pb.CobrarOrdenRequest) { p.OrdenId = "" },
		"orden que no es UUID":   func(p *pb.CobrarOrdenRequest) { p.OrdenId = "orden-1" },
		"UUID sin guiones":       func(p *pb.CobrarOrdenRequest) { p.OrdenId = strings.ReplaceAll(p.OrdenId, "-", "") },
		"reserva que no es UUID": func(p *pb.CobrarOrdenRequest) { p.ReservaId = "x" },
		"sin monto":              func(p *pb.CobrarOrdenRequest) { p.Monto = nil },
	} {
		t.Run(nombre, func(t *testing.T) {
			peticion := solicitudValida()
			cambiar(peticion)
			_, err := cliente.CobrarOrden(conPlazo(t), peticion)
			esperarError(t, err, codes.InvalidArgument, "ARGUMENTO_INVALIDO")
		})
	}
	_, err := cliente.ConsultarPago(conPlazo(t), &pb.ConsultarPagoRequest{OrdenId: "x"})
	esperarError(t, err, codes.InvalidArgument, "ARGUMENTO_INVALIDO")
	_, err = cliente.RevertirPago(conPlazo(t), &pb.RevertirPagoRequest{})
	esperarError(t, err, codes.InvalidArgument, "ARGUMENTO_INVALIDO")
}

// La tabla de la sección 4 del contrato. De estos códigos depende qué reintenta el monolito y qué abre el circuito.
func TestCadaErrorSaleConElCodigoYLaRazonDelContrato(t *testing.T) {
	for _, caso := range []struct {
		nombre string
		err    error
		codigo codes.Code
		razon  string
	}{
		{"argumento", dominio.Fallo(dominio.ArgumentoInvalido, "x"), codes.InvalidArgument, "ARGUMENTO_INVALIDO"},
		{"no encontrado", dominio.Fallo(dominio.PagoNoEncontrado, "x"), codes.NotFound, "PAGO_NO_ENCONTRADO"},
		{"cobro distinto", dominio.Fallo(dominio.CobroDistinto, "x"), codes.FailedPrecondition, "COBRO_DISTINTO"},
		{"envuelto", fmt.Errorf("tx: %w", dominio.Fallo(dominio.CobroDistinto, "x")), codes.FailedPrecondition, "COBRO_DISTINTO"},
		{"base caída", fmt.Errorf("%w: conexión rechazada", aplicacion.ErrBaseNoDisponible), codes.Unavailable, "BASE_NO_DISPONIBLE"},
		// El plazo de conexión de pgx también es DeadlineExceeded, pero la base caída manda
		{"base sin responder", fmt.Errorf("%w: %w", aplicacion.ErrBaseNoDisponible, context.DeadlineExceeded), codes.Unavailable, "BASE_NO_DISPONIBLE"},
		{"transición inválida", dominio.Fallo(dominio.TransicionInvalida, "x"), codes.Internal, "ERROR_INTERNO"},
		{"inesperado", errors.New("x"), codes.Internal, "ERROR_INTERNO"},
	} {
		t.Run(caso.nombre, func(t *testing.T) {
			cliente := clienteDe(t, &casosFalsos{
				consultar: func(context.Context, uuid.UUID) (dominio.Pago, error) { return dominio.Pago{}, caso.err }})
			_, err := cliente.ConsultarPago(conPlazo(t), &pb.ConsultarPagoRequest{OrdenId: uuid.NewString()})
			esperarError(t, err, caso.codigo, caso.razon)
		})
	}
}

func TestUnErrorInternoNoFiltraLaCausa(t *testing.T) {
	cliente := clienteDe(t, &casosFalsos{
		consultar: func(context.Context, uuid.UUID) (dominio.Pago, error) {
			return dominio.Pago{}, errors.New(`relation "pagos.pagos" does not exist`)
		},
		revertir: func(context.Context, uuid.UUID) (aplicacion.Reversion, error) { panic("puntero nulo en pagos.go") },
	})
	orden := uuid.NewString()

	_, errConsulta := cliente.ConsultarPago(conPlazo(t), &pb.ConsultarPagoRequest{OrdenId: orden})
	_, errPanico := cliente.RevertirPago(conPlazo(t), &pb.RevertirPagoRequest{OrdenId: orden})

	for _, err := range []error{errConsulta, errPanico} {
		estado := esperarError(t, err, codes.Internal, "ERROR_INTERNO")
		if estado.Message() != "Ocurrió un error interno" {
			t.Errorf("el mensaje filtra la causa: %q", estado.Message())
		}
	}
	// El pánico no tumbó el proceso: el servidor sigue respondiendo
	_, err := cliente.ConsultarPago(conPlazo(t), &pb.ConsultarPagoRequest{OrdenId: orden})
	esperarError(t, err, codes.Internal, "ERROR_INTERNO")
}

func TestElPlazoVencidoEnLaBaseSaleComoDeadlineExceeded(t *testing.T) {
	if codigo := aEstado(fmt.Errorf("consulta: %w", context.DeadlineExceeded)).Code(); codigo != codes.DeadlineExceeded {
		t.Errorf("plazo vencido: %s", codigo)
	}
	if codigo := aEstado(fmt.Errorf("consulta: %w", context.Canceled)).Code(); codigo != codes.Canceled {
		t.Errorf("llamada cancelada: %s", codigo)
	}
}

func TestRevertirDevuelveElResultadoYElPagoSiExiste(t *testing.T) {
	orden := uuid.New()
	pago := pagoDe(orden, dominio.Revertido, dominio.SinMotivo)
	reversion := aplicacion.Reversion{Resultado: aplicacion.Revertido, Pago: pago, HayPago: true, Aplicada: true}
	cliente := clienteDe(t, &casosFalsos{
		revertir: func(context.Context, uuid.UUID) (aplicacion.Reversion, error) { return reversion, nil }})
	peticion := &pb.RevertirPagoRequest{OrdenId: orden.String()}

	respuesta, err := cliente.RevertirPago(conPlazo(t), peticion)
	if err != nil || respuesta.Resultado != pb.ResultadoReversion_RESULTADO_REVERSION_REVERTIDO ||
		respuesta.Pago.GetPagoId() != pago.PagoID.String() {
		t.Fatalf("%v %v; se esperaba REVERTIDO con el pago", respuesta, err)
	}

	reversion = aplicacion.Reversion{Resultado: aplicacion.SinPagoAprobado}
	respuesta, err = cliente.RevertirPago(conPlazo(t), peticion)
	if err != nil || respuesta.Resultado != pb.ResultadoReversion_RESULTADO_REVERSION_SIN_PAGO_APROBADO ||
		respuesta.Pago != nil {
		t.Fatalf("%v %v; se esperaba SIN_PAGO_APROBADO sin pago", respuesta, err)
	}
}
