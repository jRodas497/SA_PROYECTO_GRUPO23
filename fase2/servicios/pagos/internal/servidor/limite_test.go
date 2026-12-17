package servidor

import (
	"context"
	"testing"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"

	pb "ticketera/pagos/gen/ticketerav1"
)

var (
	infoCobrar    = &grpc.UnaryServerInfo{FullMethod: pb.PagosService_CobrarOrden_FullMethodName}
	infoRevertir  = &grpc.UnaryServerInfo{FullMethod: pb.PagosService_RevertirPago_FullMethodName}
	infoConsultar = &grpc.UnaryServerInfo{FullMethod: pb.PagosService_ConsultarPago_FullMethodName}
	infoSalud     = &grpc.UnaryServerInfo{FullMethod: "/grpc.health.v1.Health/Check"}
)

func responder(context.Context, any) (any, error) { return "ok", nil }

func TestPasadoElLimiteRechazaSinEsperarYDespuesSeRecupera(t *testing.T) {
	limitar := limitarConcurrencia(2)
	dentro, salir, terminadas := make(chan struct{}), make(chan struct{}), make(chan error)
	for range 2 {
		go func() {
			_, err := limitar(context.Background(), nil, infoCobrar, func(context.Context, any) (any, error) {
				dentro <- struct{}{}
				<-salir
				return nil, nil
			})
			terminadas <- err
		}()
	}
	<-dentro
	<-dentro

	_, err := limitar(context.Background(), nil, infoCobrar, func(context.Context, any) (any, error) {
		t.Error("la llamada rechazada llegó al caso de uso")
		return nil, nil
	})
	esperarError(t, err, codes.ResourceExhausted, "PAGOS_SATURADO")

	// Con el servicio lleno, la sonda de salud tiene que pasar: si no, Kubernetes reiniciaría pods solo por la carga
	if _, err := limitar(context.Background(), nil, infoSalud, responder); err != nil {
		t.Errorf("la salud se rechazó con el servicio lleno: %v", err)
	}

	close(salir)
	for range 2 {
		if err := <-terminadas; err != nil {
			t.Errorf("una llamada dentro del límite falló: %v", err)
		}
	}
	if _, err := limitar(context.Background(), nil, infoCobrar, responder); err != nil {
		t.Errorf("no se recuperó al liberar los lugares: %v", err)
	}
}

func TestUnPanicoNoDejaElLugarOcupado(t *testing.T) {
	limitar := limitarConcurrencia(1)
	func() {
		defer func() { _ = recover() }()
		_, _ = limitar(context.Background(), nil, infoCobrar, func(context.Context, any) (any, error) { panic("x") })
	}()
	if _, err := limitar(context.Background(), nil, infoCobrar, responder); err != nil {
		t.Fatalf("el lugar quedó ocupado: %v", err)
	}
}
