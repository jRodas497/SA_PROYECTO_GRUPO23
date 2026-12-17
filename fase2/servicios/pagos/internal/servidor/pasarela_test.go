package servidor

import (
	"context"
	"testing"
	"testing/synctest"
	"time"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// Las pruebas con esperas corren en una burbuja de synctest: el reloj es simulado y una espera de 3 s no tarda nada.

func TestLaLatenciaSeAplicaAlCobroYALaReversionPeroNoALaConsulta(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pasarela := simularPasarela(Pasarela{Latencia: 3 * time.Second}, func() {})
		medir := func(llamar func()) time.Duration {
			inicio := time.Now()
			llamar()
			return time.Since(inicio)
		}
		ctx := context.Background()
		cobrar := medir(func() { _, _ = pasarela(ctx, nil, infoCobrar, responder) })
		revertir := medir(func() { _, _ = pasarela(ctx, nil, infoRevertir, responder) })
		consultar := medir(func() { _, _ = pasarela(ctx, nil, infoConsultar, responder) })
		salud := medir(func() { _, _ = pasarela(ctx, nil, infoSalud, responder) })

		if cobrar != 3*time.Second || revertir != 3*time.Second || consultar != 0 || salud != 0 {
			t.Fatalf("cobrar=%v revertir=%v consultar=%v salud=%v", cobrar, revertir, consultar, salud)
		}
	})
}

func TestSiElPlazoVenceDuranteLaLatenciaNoSeCobra(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancelar := context.WithTimeout(context.Background(), time.Second)
		defer cancelar()
		inicio := time.Now()

		_, err := simularPasarela(Pasarela{Latencia: 3 * time.Second}, func() {})(ctx, nil, infoCobrar,
			func(context.Context, any) (any, error) {
				t.Error("se cobró después de que el llamador se fue")
				return nil, nil
			})

		if status.Code(err) != codes.DeadlineExceeded || time.Since(inicio) != time.Second {
			t.Fatalf("%v después de %v; se esperaba DEADLINE_EXCEEDED al segundo", err, time.Since(inicio))
		}
	})
}

func TestElPorcentajeDeFallasSeRespetaYSeCuenta(t *testing.T) {
	for _, caso := range []struct{ porcentaje, fallas int }{{0, 0}, {30, 30}, {100, 100}} {
		contadas, sorteo := 0, 0
		pasarela := simularPasarela(Pasarela{FallasPorcentaje: caso.porcentaje,
			// Recorre 0..99 una vez, así que el resultado es exacto
			Sorteo: func(n int) int { sorteo++; return (sorteo - 1) % n }}, func() { contadas++ })
		recibidas := 0
		for range 100 {
			respuesta, err := pasarela(context.Background(), nil, infoCobrar, responder)
			if err != nil {
				esperarError(t, err, codes.Unavailable, "FALLA_SIMULADA")
				recibidas++
			} else if respuesta != "ok" {
				t.Fatal("una llamada sin falla no llegó al caso de uso")
			}
		}
		if recibidas != caso.fallas || contadas != caso.fallas {
			t.Errorf("con %d%%: %d fallas, %d contadas", caso.porcentaje, recibidas, contadas)
		}
	}
}

func TestConsultarNuncaFallaAProposito(t *testing.T) {
	pasarela := simularPasarela(Pasarela{FallasPorcentaje: 100}, func() {})
	if _, err := pasarela(context.Background(), nil, infoConsultar, responder); err != nil {
		t.Fatalf("ConsultarPago es la vía de reconciliación y falló: %v", err)
	}
}
