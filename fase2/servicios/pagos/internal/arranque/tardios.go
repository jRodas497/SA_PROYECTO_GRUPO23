package arranque

import (
	"context"
	"log/slog"
	"time"
)

// tareaDeTardios es aplicacion.AprobarPagosTardios. Devuelve cuántos pagos aprobó, también si después falló.
type tareaDeTardios interface {
	Ejecutar(ctx context.Context) (int, error)
}

// vigilarTardios aprueba cada intervalo los pagos del modo APROBAR_TARDE cuya hora llegó. Corre aunque el modo actual
// sea otro, porque pueden quedar pagos pendientes de antes. Todas las réplicas la corren: la base deja que cada pago
// lo apruebe una sola.
func vigilarTardios(ctx context.Context, intervalo time.Duration, tarea tareaDeTardios, contar func(int), registro *slog.Logger) {
	registro = registro.With("modulo", "pagos", "operacion", "aprobarPagosTardios")
	fallando := false
	for {
		select {
		case <-time.After(intervalo):
		case <-ctx.Done():
			return
		}
		aprobados, err := tarea.Ejecutar(ctx)
		if aprobados > 0 {
			contar(aprobados)
			registro.Info("Pagos tardíos aprobados", "resultado", "OK", "cantidad", aprobados)
		}
		if err != nil && !fallando && ctx.Err() == nil {
			registro.Error("No se pudieron revisar los pagos tardíos", "resultado", "EXCEPCION", "causa", err.Error())
		}
		fallando = err != nil
	}
}
