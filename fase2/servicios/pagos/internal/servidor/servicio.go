// Package servidor expone los casos de uso de Pagos por gRPC según docs/contratos/pagos.md: mensajes, errores con
// ErrorInfo, correlación, salud, límite de concurrencia y la pasarela simulada lenta o con fallas.
package servidor

import (
	"context"

	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"

	pb "ticketera/pagos/gen/ticketerav1"
	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
	"ticketera/pagos/internal/metricas"
)

// Casos son los casos de uso que atiende el servicio.
type Casos struct {
	Cobrar interface {
		Ejecutar(context.Context, aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error)
	}
	Consultar interface {
		Ejecutar(context.Context, uuid.UUID) (dominio.Pago, error)
	}
	Revertir interface {
		Ejecutar(context.Context, uuid.UUID) (aplicacion.Reversion, error)
	}
}

// Servicio implementa ticketera.v1.PagosService.
type Servicio struct {
	pb.UnimplementedPagosServiceServer
	casos    Casos
	metricas *metricas.Metricas
}

func NuevoServicio(casos Casos, m *metricas.Metricas) *Servicio {
	return &Servicio{casos: casos, metricas: m}
}

func (s *Servicio) CobrarOrden(ctx context.Context, p *pb.CobrarOrdenRequest) (*pb.CobrarOrdenResponse, error) {
	orden, err := leerID("orden_id", p.GetOrdenId())
	if err != nil {
		return nil, err
	}
	reserva, err := leerID("reserva_id", p.GetReservaId())
	if err != nil {
		return nil, err
	}
	if p.GetMonto() == nil {
		return nil, dominio.Fallo(dominio.ArgumentoInvalido, "monto es obligatorio")
	}
	resultado, err := s.casos.Cobrar.Ejecutar(ctx, aplicacion.SolicitudDeCobro{OrdenID: orden, ReservaID: reserva,
		MontoCentavos: p.GetMonto().GetCentavos(), Moneda: p.GetMonto().GetMoneda()})
	if err != nil {
		return nil, err
	}
	s.metricas.Cobro(resultado)
	return &pb.CobrarOrdenResponse{Pago: aMensaje(resultado.Pago), Creado: resultado.Creado}, nil
}

func (s *Servicio) ConsultarPago(ctx context.Context, p *pb.ConsultarPagoRequest) (*pb.ConsultarPagoResponse, error) {
	orden, err := leerID("orden_id", p.GetOrdenId())
	if err != nil {
		return nil, err
	}
	pago, err := s.casos.Consultar.Ejecutar(ctx, orden)
	if err != nil {
		return nil, err
	}
	return &pb.ConsultarPagoResponse{Pago: aMensaje(pago)}, nil
}

func (s *Servicio) RevertirPago(ctx context.Context, p *pb.RevertirPagoRequest) (*pb.RevertirPagoResponse, error) {
	orden, err := leerID("orden_id", p.GetOrdenId())
	if err != nil {
		return nil, err
	}
	reversion, err := s.casos.Revertir.Ejecutar(ctx, orden)
	if err != nil {
		return nil, err
	}
	s.metricas.Reversion(reversion)
	respuesta := &pb.RevertirPagoResponse{Resultado: resultadosDeReversion[reversion.Resultado]}
	if reversion.HayPago {
		respuesta.Pago = aMensaje(reversion.Pago)
	}
	return respuesta, nil
}

// leerID acepta solo la forma canónica de 36 caracteres. uuid.Parse también admite otras, como sin guiones o con
// llaves, que el monolito no usa.
func leerID(campo, texto string) (uuid.UUID, error) {
	if texto == "" {
		return uuid.Nil, dominio.Fallo(dominio.ArgumentoInvalido, "%s es obligatorio", campo)
	}
	id, err := uuid.Parse(texto)
	if err != nil || len(texto) != 36 {
		return uuid.Nil, dominio.Fallo(dominio.ArgumentoInvalido, "%s no es un UUID válido", campo)
	}
	return id, nil
}

var estados = map[dominio.EstadoPago]pb.EstadoPago{
	dominio.Pendiente: pb.EstadoPago_ESTADO_PAGO_PENDIENTE,
	dominio.Aprobado:  pb.EstadoPago_ESTADO_PAGO_APROBADO,
	dominio.Rechazado: pb.EstadoPago_ESTADO_PAGO_RECHAZADO,
	dominio.Revertido: pb.EstadoPago_ESTADO_PAGO_REVERTIDO,
}

var motivos = map[dominio.MotivoRechazo]pb.MotivoRechazo{
	dominio.SinMotivo:           pb.MotivoRechazo_MOTIVO_RECHAZO_NO_ESPECIFICADO,
	dominio.TarjetaRechazada:    pb.MotivoRechazo_MOTIVO_RECHAZO_TARJETA_RECHAZADA,
	dominio.FondosInsuficientes: pb.MotivoRechazo_MOTIVO_RECHAZO_FONDOS_INSUFICIENTES,
}

var resultadosDeReversion = map[aplicacion.ResultadoReversion]pb.ResultadoReversion{
	aplicacion.Revertido:       pb.ResultadoReversion_RESULTADO_REVERSION_REVERTIDO,
	aplicacion.SinPagoAprobado: pb.ResultadoReversion_RESULTADO_REVERSION_SIN_PAGO_APROBADO,
}

func aMensaje(p dominio.Pago) *pb.Pago {
	return &pb.Pago{
		PagoId:    p.PagoID.String(),
		OrdenId:   p.OrdenID.String(),
		ReservaId: p.ReservaID.String(),
		Monto:     &pb.Dinero{Moneda: p.Moneda, Centavos: p.MontoCentavos},
		Estado:    estados[p.Estado],
		Motivo:    motivos[p.Motivo],
		CreadoEn:  timestamppb.New(p.CreadoEn),
	}
}
