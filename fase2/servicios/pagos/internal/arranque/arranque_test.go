package arranque

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"

	"ticketera/pagos/internal/configuracion"
	"ticketera/pagos/internal/servidor"
)

func TestElRegistroUsaLosCamposDelMonolito(t *testing.T) {
	var salida bytes.Buffer
	NuevoRegistro(&salida).With("modulo", "pagos").Info("Hola", "resultado", "OK", "detalle", slog.GroupValue(slog.String("msg", "x")))
	var linea map[string]any
	if err := json.Unmarshal(salida.Bytes(), &linea); err != nil {
		t.Fatal(err)
	}
	hora, _ := linea["@timestamp"].(string)
	if _, err := time.Parse(time.RFC3339Nano, hora); err != nil || !strings.HasSuffix(hora, "Z") {
		t.Errorf("@timestamp = %q; debe ser UTC", hora)
	}
	if linea["message"] != "Hola" || linea["level"] != "INFO" || linea["modulo"] != "pagos" || linea["resultado"] != "OK" {
		t.Errorf("línea %v", linea)
	}
	if detalle, _ := linea["detalle"].(map[string]any); detalle["msg"] != "x" {
		t.Errorf("solo cambian los campos de la raíz: %v", linea)
	}
}

type tareaFalsa struct {
	pasadas    atomic.Int32
	resultados []int
	errores    []error
}

func (f *tareaFalsa) Ejecutar(context.Context) (int, error) {
	i := int(f.pasadas.Add(1)) - 1
	if i >= len(f.resultados) {
		return 0, nil
	}
	return f.resultados[i], f.errores[i]
}

func TestLosTardiosSeRevisanCadaIntervaloYSobrevivenAUnaFalla(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		caida := errors.New("la base no responde")
		// La tercera pasada aprueba uno y falla en el siguiente: el aprobado cuenta igual
		tarea := &tareaFalsa{resultados: []int{2, 0, 1, 0, 3}, errores: []error{nil, caida, caida, nil, nil}}
		var salida bytes.Buffer
		contados := 0
		ctx, parar := context.WithCancel(t.Context())
		fin := make(chan struct{})
		go func() {
			vigilarTardios(ctx, 5*time.Second, tarea, func(n int) { contados += n }, NuevoRegistro(&salida))
			close(fin)
		}()

		synctest.Wait()
		if tarea.pasadas.Load() != 0 {
			t.Error("la primera pasada espera el intervalo, como en la Fase 1")
		}
		time.Sleep(25 * time.Second)
		synctest.Wait()
		if tarea.pasadas.Load() != 5 || contados != 6 {
			t.Errorf("%d pasadas y %d aprobados; se esperaban 5 y 6", tarea.pasadas.Load(), contados)
		}
		if n := strings.Count(salida.String(), caida.Error()); n != 1 {
			t.Errorf("%d avisos de la misma falla", n)
		}
		parar()
		<-fin
	})
}

// configuracionDe completa lo mínimo para arrancar en una prueba.
func configuracionDe(t *testing.T, cambios map[string]string) configuracion.Configuracion {
	t.Helper()
	entorno := map[string]string{"POSTGRES_BASE": "pagos", "POSTGRES_USUARIO": "pagos", "POSTGRES_CONTRASENA": "pagos",
		"POSTGRES_PUERTO": "1", "TICKETERA_EVENTOS_SERVIDORES": "127.0.0.1:1", "TICKETERA_EVENTOS_REGISTRO_URL": "http://127.0.0.1:1",
		"TICKETERA_EVENTOS_INTERVALO": "50ms", "TICKETERA_EVENTOS_TIEMPO_ENVIO": "2s"}
	maps.Copy(entorno, cambios)
	c, err := configuracion.Leer(func(nombre string) string { return entorno[nombre] })
	if err != nil {
		t.Fatal(err)
	}
	return c
}

// salidaSegura deja leer el registro mientras el servicio escribe.
type salidaSegura struct {
	mu    sync.Mutex
	texto bytes.Buffer
}

func (s *salidaSegura) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.texto.Write(p)
}

func (s *salidaSegura) String() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.texto.String()
}

// replica es el servicio completo corriendo dentro de la prueba, en puertos libres.
type replica struct {
	conexion *grpc.ClientConn
	metricas string
	registro *salidaSegura
	apagar   func() error // pide el apagado y espera a que termine
}

func levantar(t *testing.T, c configuracion.Configuracion) *replica {
	t.Helper()
	escuchar := func() net.Listener {
		l, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		return l
	}
	escuchas := Escuchas{GRPC: escuchar(), Metricas: escuchar()}
	r := &replica{metricas: "http://" + escuchas.Metricas.Addr().String() + "/metrics", registro: &salidaSegura{}}
	ctx, cancelar := context.WithCancel(context.Background())
	fin := make(chan error, 1)
	go func() { fin <- Ejecutar(ctx, c, escuchas, NuevoRegistro(r.registro)) }()
	r.apagar = sync.OnceValue(func() error {
		cancelar()
		select {
		case err := <-fin:
			return err
		case <-time.After(30 * time.Second):
			return errors.New("el servicio no terminó en 30 s")
		}
	})
	conexion, err := grpc.NewClient(escuchas.GRPC.Addr().String(), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	r.conexion = conexion
	t.Cleanup(func() {
		_ = conexion.Close()
		_ = r.apagar()
		if t.Failed() {
			t.Logf("registro del servicio:\n%s", r.registro)
		}
	})
	return r
}

func (r *replica) salud(t *testing.T, servicio string) healthpb.HealthCheckResponse_ServingStatus {
	t.Helper()
	ctx, cancelar := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancelar()
	respuesta, err := healthpb.NewHealthClient(r.conexion).Check(ctx, &healthpb.HealthCheckRequest{Service: servicio}, grpc.WaitForReady(true))
	if err != nil {
		t.Fatalf("salud %q: %v", servicio, err)
	}
	return respuesta.Status
}

// exposicion es lo que lee Prometheus.
func (r *replica) exposicion(t *testing.T) string {
	t.Helper()
	respuesta, err := http.Get(r.metricas)
	if err != nil {
		t.Fatalf("métricas: %v", err)
	}
	defer respuesta.Body.Close()
	texto, err := io.ReadAll(respuesta.Body)
	if err != nil || respuesta.StatusCode != http.StatusOK {
		t.Fatalf("métricas: %d %v", respuesta.StatusCode, err)
	}
	return string(texto)
}

func esperar(t *testing.T, que string, plazo time.Duration, condicion func() bool) {
	t.Helper()
	for limite := time.Now().Add(plazo); !condicion(); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(limite) {
			t.Fatalf("no ocurrió en %s: %s", plazo, que)
		}
	}
}

// Con la base caída al arrancar, el proceso queda vivo y sin recibir tráfico. Si terminara, Kubernetes lo reiniciaría
// en bucle y tardaría más en volver cuando la base regrese.
func TestSinBaseElProcesoVivePeroNoRecibeTrafico(t *testing.T) {
	r := levantar(t, configuracionDe(t, nil))
	if s := r.salud(t, ""); s != healthpb.HealthCheckResponse_SERVING {
		t.Errorf("liveness = %s", s)
	}
	if s := r.salud(t, servidor.ServicioDePagos); s != healthpb.HealthCheckResponse_NOT_SERVING {
		t.Errorf("readiness = %s", s)
	}
	if !strings.Contains(r.exposicion(t), "grpc_server_handled_total") {
		t.Error("las métricas no responden")
	}
	esperar(t, "aviso de la base caída", 5*time.Second, func() bool {
		return strings.Contains(r.registro.String(), "todavía no se puede migrar")
	})
	inicio := time.Now()
	if err := r.apagar(); err != nil {
		t.Errorf("al apagar: %v", err)
	}
	if d := time.Since(inicio); d > 5*time.Second {
		t.Errorf("tardó %s en apagarse", d)
	}
}

func TestUnPuertoCerradoTerminaConError(t *testing.T) {
	cerrado, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	_ = cerrado.Close()
	abierto, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancelar := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancelar()
	if err := Ejecutar(ctx, configuracionDe(t, nil), Escuchas{GRPC: cerrado, Metricas: abierto}, NuevoRegistro(&salidaSegura{})); err == nil {
		t.Fatal("el servicio no avisó que no puede atender")
	}
}
