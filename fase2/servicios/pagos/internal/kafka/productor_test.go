package kafka

import (
	"errors"
	"net"
	"testing"
	"time"

	"ticketera/pagos/internal/relay"
)

// Con Kafka caído el envío tiene que volver dentro del plazo: mientras espera, la transacción de la Outbox sigue abierta.
func TestConKafkaCaidoElEnvioRespetaElPlazo(t *testing.T) {
	mudo, err := net.Listen("tcp", "127.0.0.1:0") // acepta conexiones y nunca responde
	if err != nil {
		t.Fatal(err)
	}
	defer mudo.Close()
	_, falso := registroReal(t)
	for nombre, servidor := range map[string]string{"puerto cerrado": "127.0.0.1:1", "no responde": mudo.Addr().String()} {
		t.Run(nombre, func(t *testing.T) {
			esquemas, _ := conRegistro(t, falso.esquemas)
			p, err := nuevo([]string{servidor}, esquemas, 300*time.Millisecond)
			if err != nil {
				t.Fatal(err)
			}
			defer p.Cerrar()
			for range 2 {
				inicio := time.Now()
				_, err = p.Publicar(t.Context(), evento("PagoAprobado", "pago-aprobado", contenidoAprobado))
				var permanente *relay.ErrorDeContenido
				if err == nil || errors.As(err, &permanente) {
					t.Fatalf("error = %v; debía ser transitorio", err)
				}
				if d := time.Since(inicio); d > 3*time.Second {
					t.Fatalf("tardó %s", d)
				}
			}
		})
	}
}

func TestUnaConfiguracionImposibleFallaAlCrear(t *testing.T) {
	if _, err := Nuevo(Opciones{Servidores: []string{""}, RegistroURL: "http://127.0.0.1:1", Plazo: time.Second}); err == nil {
		t.Error("aceptó un servidor vacío")
	}
	if _, err := Nuevo(Opciones{Servidores: []string{"127.0.0.1:1"}, RegistroURL: "registro:8081", Plazo: time.Second}); err == nil {
		t.Error("aceptó una URL sin esquema")
	}
}
