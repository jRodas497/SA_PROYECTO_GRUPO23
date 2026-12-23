package trazas

import (
	"bytes"
	"encoding/json"
	"errors"
	"log/slog"
	"strings"
	"testing"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/codes"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"go.opentelemetry.io/otel/trace"
)

const (
	traza  = "0af7651916cd43dd8448eb211c80319c"
	padre  = "b7ad6b7169203331"
	origen = "00-" + traza + "-" + padre + "-01"
)

func enMemoria(t *testing.T) *tracetest.InMemoryExporter {
	t.Helper()
	spans := tracetest.NewInMemoryExporter()
	anterior := otel.GetTracerProvider()
	otel.SetTracerProvider(sdktrace.NewTracerProvider(sdktrace.WithSyncer(spans)))
	t.Cleanup(func() { otel.SetTracerProvider(anterior) })
	return spans
}

func TestElEnvioContinuaLaTrazaGuardada(t *testing.T) {
	spans := enMemoria(t)
	ctx, span := IniciarEnvio(t.Context(), origen, "pago-aprobado", "reserva-1")
	enviado := De(ctx)
	Terminar(span, errors.New("kafka no responde"))

	s := spans.GetSpans()[0]
	if s.SpanContext.TraceID().String() != traza || s.Parent.SpanID().String() != padre || s.SpanKind != trace.SpanKindProducer {
		t.Fatalf("span %+v", s)
	}
	// El mensaje lleva el id del envío, no el del cobro: así el consumidor cuelga del envío
	if enviado != "00-"+traza+"-"+s.SpanContext.SpanID().String()+"-01" {
		t.Errorf("traceparent enviado %q", enviado)
	}
	if s.Status.Code != codes.Error || s.Status.Description != "kafka no responde" {
		t.Errorf("estado %+v", s.Status)
	}
}

func TestSinTraceparentValidoEmpiezaUnaTraza(t *testing.T) {
	enMemoria(t)
	for _, guardado := range []string{"", "basura", "00-" + strings.Repeat("0", 32) + "-" + padre + "-01"} {
		ctx, span := IniciarEnvio(t.Context(), guardado, "pago-aprobado", "reserva-1")
		if id := trace.SpanContextFromContext(ctx).TraceID(); !id.IsValid() || id.String() == traza {
			t.Errorf("con %q la traza fue %s", guardado, id)
		}
		span.End()
	}
}

func TestElRegistroLlevaLosIdsDeLaTraza(t *testing.T) {
	enMemoria(t)
	var salida bytes.Buffer
	registro := slog.New(EnRegistro(slog.NewJSONHandler(&salida, nil))).With("modulo", "pagos")
	registro.InfoContext(t.Context(), "sin traza")
	if strings.Contains(salida.String(), "trace_id") {
		t.Fatalf("agregó un trace_id vacío: %s", salida.String())
	}
	salida.Reset()
	ctx, span := IniciarEnvio(t.Context(), origen, "pago-aprobado", "reserva-1")
	defer span.End()
	registro.InfoContext(ctx, "con traza")
	var linea map[string]any
	if err := json.Unmarshal(salida.Bytes(), &linea); err != nil {
		t.Fatal(err)
	}
	if linea["trace_id"] != traza || linea["span_id"] != span.SpanContext().SpanID().String() || linea["modulo"] != "pagos" {
		t.Fatalf("línea %v", linea)
	}
}
