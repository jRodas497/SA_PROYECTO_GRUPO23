package arranque

import (
	"io"
	"log/slog"
	"time"

	"ticketera/pagos/internal/trazas"
)

// NuevoRegistro escribe JSON con los nombres de campo del monolito (@timestamp, message, level), para que una misma
// búsqueda sirva en todos los servicios. Dentro de una traza agrega trace_id y span_id.
func NuevoRegistro(salida io.Writer) *slog.Logger {
	return slog.New(trazas.EnRegistro(slog.NewJSONHandler(salida, &slog.HandlerOptions{
		ReplaceAttr: func(grupos []string, campo slog.Attr) slog.Attr {
			if len(grupos) > 0 {
				return campo
			}
			switch campo.Key {
			case slog.TimeKey:
				return slog.String("@timestamp", campo.Value.Time().UTC().Format(time.RFC3339Nano))
			case slog.MessageKey:
				campo.Key = "message"
			}
			return campo
		},
	})))
}
