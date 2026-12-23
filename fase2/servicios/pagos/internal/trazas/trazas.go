// Package trazas configura OpenTelemetry y lleva el contexto de traza a través de la Outbox. Parte de la
// instrumentación de Pagos de la Práctica 6 (internal/observabilidad), adaptada a este servicio, que recibe gRPC y
// publica en Kafka por el relay.
package trazas

import (
	"context"
	"fmt"
	"log/slog"
	"os"
	"time"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracegrpc"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/trace"
	"google.golang.org/grpc"
	"google.golang.org/grpc/backoff"
)

// Clave es el nombre de la metadata gRPC y del header de Kafka, el estándar de W3C.
const Clave = "traceparent"

const servicio = "pagos"

var formato = propagation.TraceContext{}

// reconexion acota la espera entre intentos de conexión con el Collector. gRPC la hace crecer hasta 2 minutos por
// defecto: después de restaurar el Collector, las trazas seguirían perdiéndose todo ese tiempo.
var reconexion = grpc.ConnectParams{
	Backoff:           backoff.Config{BaseDelay: time.Second, Multiplier: 1.6, Jitter: 0.2, MaxDelay: 5 * time.Second},
	MinConnectTimeout: 5 * time.Second,
}

// Iniciar configura el SDK con las variables estándar:
//
//   - OTEL_EXPORTER_OTLP_ENDPOINT: Collector, por OTLP/gRPC. Vacía, no se exporta nada, pero los spans se crean igual y
//     los registros conservan su trace_id.
//   - OTEL_SERVICE_NAME: por defecto, pagos.
//   - OTEL_TRACES_SAMPLER y OTEL_TRACES_SAMPLER_ARG: muestreo; las lee el SDK.
//
// Un Collector caído no detiene los cobros: el exportador falla en segundo plano y lo dice en el registro. La función
// devuelta envía los spans pendientes y cierra el SDK.
func Iniciar(ctx context.Context, registro *slog.Logger) (func(context.Context) error, error) {
	registro = registro.With("modulo", "pagos")
	// Los atributos del entorno van al final para que OTEL_SERVICE_NAME tenga prioridad
	recurso, err := resource.New(ctx, resource.WithAttributes(attribute.String("service.name", servicio)),
		resource.WithTelemetrySDK(), resource.WithFromEnv())
	if err != nil {
		return nil, fmt.Errorf("describir el servicio para OpenTelemetry: %w", err)
	}
	destino := os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT")
	otel.SetErrorHandler(otel.ErrorHandlerFunc(func(err error) {
		registro.Warn("No se pudieron exportar las trazas", "destino", destino, "causa", err.Error())
	}))
	otel.SetTextMapPropagator(formato)

	opciones := []sdktrace.TracerProviderOption{sdktrace.WithResource(recurso)}
	if destino == "" {
		registro.Info("OTEL_EXPORTER_OTLP_ENDPOINT está vacía: las trazas no se exportan")
	} else {
		// No se conecta todavía: lee el destino del entorno
		exportador, err := otlptracegrpc.New(ctx, otlptracegrpc.WithDialOption(grpc.WithConnectParams(reconexion)))
		if err != nil {
			return nil, fmt.Errorf("crear el exportador OTLP: %w", err)
		}
		opciones = append(opciones, sdktrace.WithBatcher(exportador))
	}
	proveedor := sdktrace.NewTracerProvider(opciones...)
	otel.SetTracerProvider(proveedor)
	return proveedor.Shutdown, nil
}

// De devuelve el traceparent del span activo, o "" si no hay traza.
func De(ctx context.Context) string {
	portador := propagation.MapCarrier{}
	formato.Inject(ctx, portador)
	return portador[Clave]
}

// IniciarEnvio abre el span PRODUCER de un evento de la Outbox. Es hijo del traceparent que se guardó con el evento; un
// evento sin él, o con uno que no se entiende, empieza una traza nueva. El traceparent del contexto devuelto es el que
// va en el header del mensaje.
func IniciarEnvio(ctx context.Context, traceparent, topico, clave string) (context.Context, trace.Span) {
	ctx = formato.Extract(ctx, propagation.MapCarrier{Clave: traceparent})
	return otel.Tracer("ticketera/pagos/relay").Start(ctx, "send "+topico, trace.WithSpanKind(trace.SpanKindProducer),
		trace.WithAttributes(
			attribute.String("messaging.system", "kafka"),
			attribute.String("messaging.operation.name", "send"),
			attribute.String("messaging.operation.type", "send"),
			attribute.String("messaging.destination.name", topico),
			attribute.String("messaging.kafka.message.key", clave),
		))
}

// Terminar cierra el span y lo marca con error si err no es nil.
func Terminar(span trace.Span, err error) {
	if err != nil {
		span.RecordError(err)
		span.SetStatus(codes.Error, err.Error())
	}
	span.End()
}

// EnRegistro agrega trace_id y span_id a lo que se registra con el contexto de un span, para pasar de un log a su traza.
func EnRegistro(h slog.Handler) slog.Handler { return conTraza{h} }

type conTraza struct{ slog.Handler }

func (h conTraza) Handle(ctx context.Context, r slog.Record) error {
	if s := trace.SpanContextFromContext(ctx); s.IsValid() {
		r.AddAttrs(slog.String("trace_id", s.TraceID().String()), slog.String("span_id", s.SpanID().String()))
	}
	return h.Handler.Handle(ctx, r)
}

func (h conTraza) WithAttrs(campos []slog.Attr) slog.Handler {
	return conTraza{h.Handler.WithAttrs(campos)}
}

func (h conTraza) WithGroup(nombre string) slog.Handler { return conTraza{h.Handler.WithGroup(nombre)} }
