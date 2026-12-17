package servidor

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	healthpb "google.golang.org/grpc/health/grpc_health_v1"
)

func estadoDe(t *testing.T, s *Salud, servicio string) healthpb.HealthCheckResponse_ServingStatus {
	t.Helper()
	r, err := s.servidor.Check(context.Background(), &healthpb.HealthCheckRequest{Service: servicio})
	if err != nil {
		t.Fatal(err)
	}
	return r.Status
}

func TestLaBaseCaidaSacaAlServicioPeroNoAlProceso(t *testing.T) {
	const si, no = healthpb.HealthCheckResponse_SERVING, healthpb.HealthCheckResponse_NOT_SERVING
	synctest.Test(t, func(t *testing.T) {
		var caida atomic.Bool
		ping := func(context.Context) error {
			if caida.Load() {
				return errors.New("conexión rechazada")
			}
			return nil
		}
		b := &bitacora{}
		salud := NuevaSalud(ping, b.registro())
		comprobar := func(momento string, proceso, pagos healthpb.HealthCheckResponse_ServingStatus) {
			t.Helper()
			if p, s := estadoDe(t, salud, ""), estadoDe(t, salud, ServicioDePagos); p != proceso || s != pagos {
				t.Errorf("%s: proceso=%s pagos=%s; se esperaba %s y %s", momento, p, s, proceso, pagos)
			}
		}
		// Antes del primer ping no se sabe si la base responde: vivo, pero todavía sin tráfico
		comprobar("al arrancar", si, no)

		ctx, cancelar := context.WithCancel(context.Background())
		go salud.Vigilar(ctx, 2*time.Second)
		synctest.Wait()
		comprobar("con la base arriba", si, si)

		caida.Store(true)
		time.Sleep(10 * time.Second)
		synctest.Wait()
		comprobar("con la base caída", si, no)

		caida.Store(false)
		time.Sleep(2 * time.Second)
		synctest.Wait()
		comprobar("cuando la base vuelve", si, si)

		cancelar()
		synctest.Wait()
		if n := len(b.lineas(t)); n != 3 {
			t.Errorf("%d líneas; se esperaba una por cambio (sube, cae, vuelve), no una por ping", n)
		}

		salud.Apagar()
		comprobar("al apagar", no, no)
	})
}

func TestUnPingColgadoCuentaComoBaseCaida(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var colgada atomic.Bool
		salud := NuevaSalud(func(ctx context.Context) error {
			if colgada.Load() {
				<-ctx.Done()
				return ctx.Err()
			}
			return nil
		}, (&bitacora{}).registro())
		ctx, cancelar := context.WithCancel(context.Background())
		defer cancelar()
		go salud.Vigilar(ctx, 2*time.Second)
		synctest.Wait()

		colgada.Store(true)
		time.Sleep(5 * time.Second)
		synctest.Wait()

		if e := estadoDe(t, salud, ServicioDePagos); e != healthpb.HealthCheckResponse_NOT_SERVING {
			t.Fatalf("%s; una base que no contesta tiene que sacar al pod", e)
		}
	})
}

func TestSiLaBaseYaEstaCaidaAlArrancarQuedaRegistrado(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		b := &bitacora{}
		salud := NuevaSalud(func(context.Context) error { return errors.New("conexión rechazada") }, b.registro())
		ctx, cancelar := context.WithCancel(context.Background())
		defer cancelar()
		go salud.Vigilar(ctx, 2*time.Second)
		time.Sleep(10 * time.Second)
		synctest.Wait()

		// Sin esta línea, un pod que nunca llega a Ready no diría por qué
		if l := b.lineas(t); len(l) != 1 || l[0]["causa"] != "conexión rechazada" {
			t.Fatalf("líneas %v; se esperaba una sola, con la causa", l)
		}
	})
}
