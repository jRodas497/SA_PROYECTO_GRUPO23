package servidor

import (
	"context"
	"net"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/test/bufconn"

	pb "ticketera/pagos/gen/ticketerav1"
	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/correlacion"
	"ticketera/pagos/internal/dominio"
	"ticketera/pagos/internal/metricas"
)

// completo levanta el servidor como en producción, con casos de uso falsos.
func completo(t *testing.T, c *casosFalsos, cambiar func(*Opciones)) (*grpc.ClientConn, *bitacora, func() string) {
	t.Helper()
	b, m := &bitacora{}, metricas.Nuevas()
	o := Opciones{Casos: c.casos(), Metricas: m, Registro: b.registro(), MaxConcurrencia: 8,
		Salud: NuevaSalud(func(context.Context) error { return nil }, b.registro())}
	if cambiar != nil {
		cambiar(&o)
	}
	return conectar(t, Nuevo(o)), b, func() string {
		r := httptest.NewRecorder()
		m.Manejador().ServeHTTP(r, httptest.NewRequest("GET", "/metrics", nil))
		return r.Body.String()
	}
}

func handled(metodo, codigo, valor string) string {
	return `grpc_server_handled_total{grpc_code="` + codigo + `",grpc_method="` + metodo +
		`",grpc_service="ticketera.v1.PagosService",grpc_type="unary"} ` + valor + "\n"
}

// Los rechazos del límite, las fallas simuladas y los pánicos ocurren antes de terminar el caso de uso. Si el orden
// de los interceptores cambia, dejan de contarse o pierden el id de correlación.
func TestTodosLosFinalesSeMidenYLlevanCorrelacion(t *testing.T) {
	for _, caso := range []struct {
		nombre  string
		cambiar func(*Opciones)
		cobrar  func(context.Context, aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error)
		codigo  codes.Code
		razon   string
	}{
		{"saturado", func(o *Opciones) { o.MaxConcurrencia = 0 }, nil, codes.ResourceExhausted, "PAGOS_SATURADO"},
		{"falla simulada", func(o *Opciones) { o.Pasarela.FallasPorcentaje = 100 }, nil, codes.Unavailable, "FALLA_SIMULADA"},
		{"pánico", nil, func(context.Context, aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error) {
			panic("x")
		}, codes.Internal, "ERROR_INTERNO"},
		{"negocio", nil, func(context.Context, aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error) {
			return aplicacion.ResultadoCobro{}, dominio.Fallo(dominio.CobroDistinto, "x")
		}, codes.FailedPrecondition, "COBRO_DISTINTO"},
	} {
		t.Run(caso.nombre, func(t *testing.T) {
			conexion, b, exposicion := completo(t, &casosFalsos{cobrar: caso.cobrar}, caso.cambiar)
			ctx := metadata.AppendToOutgoingContext(conPlazo(t), correlacion.Clave, "compra-1")
			var cabeceras metadata.MD

			_, err := pb.NewPagosServiceClient(conexion).CobrarOrden(ctx, solicitudValida(), grpc.Header(&cabeceras))

			esperarError(t, err, caso.codigo, caso.razon)
			if v := cabeceras.Get(correlacion.Clave); len(v) != 1 || v[0] != "compra-1" {
				t.Errorf("correlación en la respuesta: %v", v)
			}
			if l := b.lineas(t); len(l) != 1 || l[0]["correlationId"] != "compra-1" {
				t.Errorf("registro: %v", l)
			}
			if linea := handled("CobrarOrden", caso.codigo.String(), "1"); !strings.Contains(exposicion(), linea) {
				t.Errorf("falta %s", linea)
			}
		})
	}
}

func TestConLaPasarelaLentaElLimiteProtegeAlServicio(t *testing.T) {
	dentro := make(chan struct{}, 1)
	conexion, _, exposicion := completo(t, &casosFalsos{}, func(o *Opciones) {
		o.MaxConcurrencia = 1
		// El sorteo corre justo después de la latencia; avisa que la primera llamada ya ocupa el lugar
		o.Pasarela = Pasarela{FallasPorcentaje: 100, Sorteo: func(int) int {
			dentro <- struct{}{}
			time.Sleep(200 * time.Millisecond)
			return 0
		}}
	})
	cliente := pb.NewPagosServiceClient(conexion)
	primera := make(chan error, 1)
	go func() {
		_, err := cliente.CobrarOrden(conPlazo(t), solicitudValida())
		primera <- err
	}()
	<-dentro

	_, err := cliente.CobrarOrden(conPlazo(t), solicitudValida())
	esperarError(t, err, codes.ResourceExhausted, "PAGOS_SATURADO")
	esperarError(t, <-primera, codes.Unavailable, "FALLA_SIMULADA")
	if !strings.Contains(exposicion(), "\nticketera_pagos_fallas_simuladas_total 1\n") {
		t.Error("la falla simulada no se contó")
	}
}

func TestUnCobroCorrectoSumaEnREDYEnNegocio(t *testing.T) {
	conexion, _, exposicion := completo(t, &casosFalsos{
		cobrar: func(_ context.Context, s aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error) {
			return aplicacion.ResultadoCobro{Pago: pagoDe(s.OrdenID, dominio.Aprobado, dominio.SinMotivo), Creado: true}, nil
		},
		revertir: func(context.Context, uuid.UUID) (aplicacion.Reversion, error) {
			return aplicacion.Reversion{Resultado: aplicacion.SinPagoAprobado}, nil
		}}, nil)
	cliente := pb.NewPagosServiceClient(conexion)
	if antes := exposicion(); !strings.Contains(antes, handled("ConsultarPago", "OK", "0")) {
		t.Error("las series RED no existen antes de la primera llamada")
	}

	if _, err := cliente.CobrarOrden(conPlazo(t), solicitudValida()); err != nil {
		t.Fatal(err)
	}
	if _, err := cliente.RevertirPago(conPlazo(t), &pb.RevertirPagoRequest{OrdenId: uuid.NewString()}); err != nil {
		t.Fatal(err)
	}

	texto := exposicion()
	for _, linea := range []string{
		handled("CobrarOrden", "OK", "1"),
		`ticketera_pagos_cobros_total{resultado="aprobado"} 1` + "\n",
		`ticketera_pagos_reversiones_total{resultado="sin_pago_aprobado"} 1` + "\n",
		`grpc_server_handling_seconds_bucket{grpc_method="CobrarOrden",grpc_service="ticketera.v1.PagosService",grpc_type="unary",le="0.005"}`,
		`grpc_server_handling_seconds_bucket{grpc_method="CobrarOrden",grpc_service="ticketera.v1.PagosService",grpc_type="unary",le="10"} 1` + "\n",
	} {
		if !strings.Contains(texto, linea) {
			t.Errorf("falta %s", linea)
		}
	}
}

func TestLaSaludRespondePorLaRedConLosDosServicios(t *testing.T) {
	var salud *Salud
	conexion, _, _ := completo(t, &casosFalsos{}, func(o *Opciones) { salud = o.Salud })
	ctx, cancelar := context.WithCancel(context.Background())
	defer cancelar()
	go salud.Vigilar(ctx, 10*time.Millisecond)
	cliente := healthpb.NewHealthClient(conexion)

	// Espera a la primera consulta de la base, como la sonda de readiness
	for limite := time.Now().Add(3 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		r, err := cliente.Check(conPlazo(t), &healthpb.HealthCheckRequest{Service: "ticketera.v1.PagosService"})
		if err != nil {
			t.Fatal(err)
		}
		if r.Status == healthpb.HealthCheckResponse_SERVING {
			break
		}
		if time.Now().After(limite) {
			t.Fatal("Pagos nunca llegó a SERVING")
		}
	}
	if r, err := cliente.Check(conPlazo(t), &healthpb.HealthCheckRequest{}); err != nil ||
		r.Status != healthpb.HealthCheckResponse_SERVING {
		t.Fatalf("proceso: %v %v", r, err)
	}
}

// Una conexión gRPC vive mucho y el cliente solo vuelve a consultar el DNS cuando se corta. Sin un límite de edad, las
// réplicas que agrega el HPA no recibirían llamadas.
func TestElServidorRenuevaLasConexionesSinCortarLlamadas(t *testing.T) {
	casos := &casosFalsos{consultar: func(_ context.Context, orden uuid.UUID) (dominio.Pago, error) {
		return pagoDe(orden, dominio.Aprobado, dominio.SinMotivo), nil
	}}
	m := metricas.Nuevas()
	registro := (&bitacora{}).registro()
	escucha := bufconn.Listen(1 << 20)
	s := Nuevo(Opciones{Casos: casos.casos(), Salud: NuevaSalud(nil, registro), Metricas: m, Registro: registro,
		MaxConcurrencia: 4, EdadDeConexion: 100 * time.Millisecond})
	go func() { _ = s.Serve(escucha) }()
	defer s.Stop()

	var conexiones atomic.Int32
	cliente, err := grpc.NewClient("passthrough:///bufconn",
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) {
			conexiones.Add(1)
			return escucha.DialContext(ctx)
		}), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	defer cliente.Close()

	for limite := time.Now().Add(5 * time.Second); conexiones.Load() < 3; time.Sleep(5 * time.Millisecond) {
		if time.Now().After(limite) {
			t.Fatalf("%d conexiones en 5 s; el servidor no las renueva", conexiones.Load())
		}
		if _, err := pb.NewPagosServiceClient(cliente).ConsultarPago(conPlazo(t),
			&pb.ConsultarPagoRequest{OrdenId: uuid.NewString()}); err != nil {
			t.Fatalf("se cortó una llamada: %v", err)
		}
	}
}
