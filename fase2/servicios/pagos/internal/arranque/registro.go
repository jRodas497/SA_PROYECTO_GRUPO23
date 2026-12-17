package arranque

import (
	"io"
	"log/slog"
	"time"
)

// NuevoRegistro escribe JSON con los nombres de campo del monolito (@timestamp, message, level), para que una misma
// búsqueda sirva en todos los servicios.
func NuevoRegistro(salida io.Writer) *slog.Logger {
	return slog.New(slog.NewJSONHandler(salida, &slog.HandlerOptions{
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
	}))
}
