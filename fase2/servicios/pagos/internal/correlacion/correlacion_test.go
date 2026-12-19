package correlacion

import (
	"context"
	"strings"
	"testing"
)

func TestAceptaSoloElFormatoDeLaFase1(t *testing.T) {
	validos := []string{"a", "fixture-cobro-1", "ORDEN_1:intento-2", strings.Repeat("x", 64)}
	for _, id := range validos {
		if !Valido(id) {
			t.Errorf("%q debería ser válido", id)
		}
	}
	invalidos := []string{"", strings.Repeat("x", 65), "con espacio", "salto\nde-linea", "ñandú", "a/b"}
	for _, id := range invalidos {
		if Valido(id) {
			t.Errorf("%q no debería ser válido", id)
		}
	}
}

func TestUnIdInvalidoSeReemplazaPorUnoNuevo(t *testing.T) {
	if got := AceptarONuevo("fixture-cobro-1"); got != "fixture-cobro-1" {
		t.Fatalf("se cambió un id válido: %q", got)
	}
	nuevo := AceptarONuevo("con espacio")
	if !Valido(nuevo) || nuevo == "con espacio" {
		t.Fatalf("id generado %q", nuevo)
	}
	if otro := AceptarONuevo(""); otro == nuevo {
		t.Fatal("dos ids generados son iguales")
	}
}

func TestViajaEnElContexto(t *testing.T) {
	if got := De(context.Background()); got != "" {
		t.Fatalf("un contexto sin correlación devolvió %q", got)
	}
	ctx := Con(context.Background(), "fixture-cobro-1")
	if got := De(ctx); got != "fixture-cobro-1" {
		t.Fatalf("De(Con(id)) = %q", got)
	}
}
