package servidor

import (
	"context"
	"errors"
	"strings"
	"testing"

	"github.com/google/uuid"
	"google.golang.org/grpc"
	"google.golang.org/grpc/metadata"

	pb "ticketera/pagos/gen/ticketerav1"
	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/correlacion"
	"ticketera/pagos/internal/dominio"
	"ticketera/pagos/internal/metricas"
)

func clienteConRegistro(t *testing.T, c *casosFalsos) (pb.PagosServiceClient, *bitacora) {
	t.Helper()
	b := &bitacora{}
	s := grpc.NewServer(grpc.ChainUnaryInterceptor(correlacionYRegistro(b.registro()), traducirErrores))
	pb.RegisterPagosServiceServer(s, NuevoServicio(c.casos(), metricas.Nuevas()))
	return pb.NewPagosServiceClient(conectar(t, s)), b
}

func TestElIdDeCorrelacionLlegaAlCasoDeUsoYVuelveEnLaRespuesta(t *testing.T) {
	var visto string
	cliente, _ := clienteConRegistro(t, &casosFalsos{
		consultar: func(ctx context.Context, orden uuid.UUID) (dominio.Pago, error) {
			visto = correlacion.De(ctx)
			return pagoDe(orden, dominio.Aprobado, dominio.SinMotivo), nil
		}})

	for nombre, caso := range map[string]struct {
		enviado string
		seUsa   bool
	}{
		"válido":                       {"compra-123", true},
		"ausente":                      {"", false},
		"con caracteres no permitidos": {"id con espacios", false},
		"demasiado largo":              {strings.Repeat("a", 65), false},
	} {
		t.Run(nombre, func(t *testing.T) {
			ctx := conPlazo(t)
			if caso.enviado != "" {
				ctx = metadata.AppendToOutgoingContext(ctx, correlacion.Clave, caso.enviado)
			}
			var cabeceras metadata.MD
			_, err := cliente.ConsultarPago(ctx, &pb.ConsultarPagoRequest{OrdenId: uuid.NewString()}, grpc.Header(&cabeceras))
			if err != nil {
				t.Fatal(err)
			}
			if vuelta := cabeceras.Get(correlacion.Clave); len(vuelta) != 1 || vuelta[0] != visto {
				t.Fatalf("la respuesta trae %v y el caso de uso vio %q", vuelta, visto)
			}
			if !correlacion.Valido(visto) || (visto == caso.enviado) != caso.seUsa {
				t.Fatalf("enviado %q, usado %q", caso.enviado, visto)
			}
		})
	}
}

func TestUnErrorTambienDevuelveElIdDeCorrelacion(t *testing.T) {
	cliente, _ := clienteConRegistro(t, &casosFalsos{})
	ctx := metadata.AppendToOutgoingContext(conPlazo(t), correlacion.Clave, "compra-9")
	var cabeceras metadata.MD

	_, err := cliente.ConsultarPago(ctx, &pb.ConsultarPagoRequest{OrdenId: "x"}, grpc.Header(&cabeceras))

	if err == nil || len(cabeceras.Get(correlacion.Clave)) != 1 || cabeceras.Get(correlacion.Clave)[0] != "compra-9" {
		t.Fatalf("err=%v cabeceras=%v", err, cabeceras)
	}
}

func TestCadaLlamadaDejaUnaLineaConLosCamposDeLaFase1(t *testing.T) {
	var falla error
	cliente, b := clienteConRegistro(t, &casosFalsos{
		cobrar: func(_ context.Context, s aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error) {
			return aplicacion.ResultadoCobro{Pago: pagoDe(s.OrdenID, dominio.Aprobado, dominio.SinMotivo), Creado: true}, falla
		}})
	ctx := metadata.AppendToOutgoingContext(conPlazo(t), correlacion.Clave, "compra-7", "authorization", "Bearer secreto")
	peticion := solicitudValida()

	_, _ = cliente.CobrarOrden(ctx, peticion)
	falla = dominio.Fallo(dominio.CobroDistinto, "otro monto")
	_, _ = cliente.CobrarOrden(ctx, peticion)
	falla = errors.New("columna desconocida")
	_, _ = cliente.CobrarOrden(ctx, peticion)

	lineas := b.lineas(t)
	if len(lineas) != 3 {
		t.Fatalf("%d líneas; se esperaba una por llamada", len(lineas))
	}
	for i, esperado := range []struct{ nivel, resultado string }{
		{"INFO", "OK"}, {"INFO", "FAILED_PRECONDITION"}, {"ERROR", "INTERNAL"},
	} {
		l := lineas[i]
		if l["level"] != esperado.nivel || l["resultado"] != esperado.resultado || l["modulo"] != "pagos" ||
			l["operacion"] != "ticketera.v1.PagosService/CobrarOrden" || l["correlationId"] != "compra-7" {
			t.Errorf("línea %d: %v; se esperaba %s %s", i, l, esperado.nivel, esperado.resultado)
		}
		if _, ok := l["duracionMs"].(float64); !ok {
			t.Errorf("línea %d sin duracionMs: %v", i, l)
		}
	}
	// La causa que el cliente no ve tiene que quedar en el registro, o un INTERNAL no se podría diagnosticar
	if causa, _ := lineas[2]["causa"].(string); !strings.Contains(causa, "columna desconocida") {
		t.Errorf("el INTERNAL no registra su causa: %v", lineas[2])
	}
	if strings.Contains(b.texto.String(), "secreto") {
		t.Error("el registro contiene la metadata authorization")
	}
}

func TestLasConsultasDeSaludVanEnDebug(t *testing.T) {
	b := &bitacora{}
	_, err := correlacionYRegistro(b.registro())(context.Background(), nil,
		&grpc.UnaryServerInfo{FullMethod: "/grpc.health.v1.Health/Check"},
		func(context.Context, any) (any, error) { return nil, nil })
	if lineas := b.lineas(t); err != nil || len(lineas) != 1 || lineas[0]["level"] != "DEBUG" {
		t.Fatalf("err=%v líneas=%v", err, lineas)
	}
}
