package servidor

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"

	pb "ticketera/pagos/gen/ticketerav1"
	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
)

// casosFalsos son casos de uso con respuesta programada. Aquí se prueba la capa gRPC; las reglas de negocio y la
// base tienen sus propias pruebas.
type casosFalsos struct {
	cobrar    func(context.Context, aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error)
	consultar func(context.Context, uuid.UUID) (dominio.Pago, error)
	revertir  func(context.Context, uuid.UUID) (aplicacion.Reversion, error)
}

type cobrarFalso struct{ c *casosFalsos }
type consultarFalso struct{ c *casosFalsos }
type revertirFalso struct{ c *casosFalsos }

func (f cobrarFalso) Ejecutar(ctx context.Context, s aplicacion.SolicitudDeCobro) (aplicacion.ResultadoCobro, error) {
	return f.c.cobrar(ctx, s)
}
func (f consultarFalso) Ejecutar(ctx context.Context, orden uuid.UUID) (dominio.Pago, error) {
	return f.c.consultar(ctx, orden)
}
func (f revertirFalso) Ejecutar(ctx context.Context, orden uuid.UUID) (aplicacion.Reversion, error) {
	return f.c.revertir(ctx, orden)
}

func (c *casosFalsos) casos() Casos {
	return Casos{Cobrar: cobrarFalso{c}, Consultar: consultarFalso{c}, Revertir: revertirFalso{c}}
}

// conectar levanta el servidor sobre una conexión en memoria (bufconn) y devuelve un cliente. Pasa por todo gRPC:
// serialización, interceptores, metadata y estados.
func conectar(t *testing.T, s *grpc.Server) *grpc.ClientConn {
	t.Helper()
	escucha := bufconn.Listen(1 << 20)
	go func() { _ = s.Serve(escucha) }()
	conexion, err := grpc.NewClient("passthrough:///bufconn",
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return escucha.DialContext(ctx) }),
		grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = conexion.Close()
		s.Stop()
	})
	return conexion
}

// conPlazo es el contexto de una llamada de prueba; evita que una falla deje la prueba colgada.
func conPlazo(t *testing.T) context.Context {
	t.Helper()
	ctx, cancelar := context.WithTimeout(context.Background(), 5*time.Second)
	t.Cleanup(cancelar)
	return ctx
}

var creado = time.Date(2026, 12, 15, 21, 0, 0, 123456000, time.UTC)

func pagoDe(orden uuid.UUID, estado dominio.EstadoPago, motivo dominio.MotivoRechazo) dominio.Pago {
	return dominio.Pago{PagoID: uuid.New(), OrdenID: orden, ReservaID: uuid.New(), MontoCentavos: 45_000,
		Moneda: "GTQ", Estado: estado, Motivo: motivo, CreadoEn: creado}
}

func solicitudValida() *pb.CobrarOrdenRequest {
	return &pb.CobrarOrdenRequest{OrdenId: uuid.NewString(), ReservaId: uuid.NewString(),
		Monto: &pb.Dinero{Moneda: "GTQ", Centavos: 45_000}}
}

// esperarError comprueba el código y el ErrorInfo, que es lo que lee el orquestador.
func esperarError(t *testing.T, err error, codigo codes.Code, razon string) *status.Status {
	t.Helper()
	estado := status.Convert(err)
	if estado.Code() != codigo {
		t.Fatalf("código %s (%v); se esperaba %s", estado.Code(), err, codigo)
	}
	for _, detalle := range estado.Details() {
		if info, ok := detalle.(*errdetails.ErrorInfo); ok {
			if info.Reason != razon || info.Domain != "ticketera.v1" {
				t.Fatalf("ErrorInfo %s/%s; se esperaba ticketera.v1/%s", info.Domain, info.Reason, razon)
			}
			return estado
		}
	}
	t.Fatalf("el error %v no trae ErrorInfo", err)
	return nil
}

// bitacora captura el registro en JSON para revisar qué se escribió. Un slog.Handler puede recibir líneas de
// varias goroutines a la vez.
type bitacora struct {
	mu    sync.Mutex
	texto bytes.Buffer
}

func (b *bitacora) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.texto.Write(p)
}

func (b *bitacora) registro() *slog.Logger {
	return slog.New(slog.NewJSONHandler(b, &slog.HandlerOptions{Level: slog.LevelDebug}))
}

func (b *bitacora) lineas(t *testing.T) []map[string]any {
	t.Helper()
	b.mu.Lock()
	defer b.mu.Unlock()
	var lineas []map[string]any
	for _, linea := range bytes.Split(bytes.TrimSpace(b.texto.Bytes()), []byte("\n")) {
		if len(linea) == 0 {
			continue
		}
		var campos map[string]any
		if err := json.Unmarshal(linea, &campos); err != nil {
			t.Fatalf("línea que no es JSON: %s", linea)
		}
		lineas = append(lineas, campos)
	}
	return lineas
}
