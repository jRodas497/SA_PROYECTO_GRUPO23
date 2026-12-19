package metricas

import (
	"io"
	"net/http/httptest"
	"strings"
	"testing"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
)

// exposicion es el texto que lee Prometheus en /metrics.
func exposicion(t *testing.T, m *Metricas) string {
	t.Helper()
	respuesta := httptest.NewRecorder()
	m.Manejador().ServeHTTP(respuesta, httptest.NewRequest("GET", "/metrics", nil))
	texto, err := io.ReadAll(respuesta.Result().Body)
	if err != nil || respuesta.Code != 200 {
		t.Fatalf("GET /metrics: %d %v", respuesta.Code, err)
	}
	return string(texto)
}

func tieneLineas(t *testing.T, texto string, lineas ...string) {
	t.Helper()
	for _, linea := range lineas {
		if !strings.Contains(texto, "\n"+linea+"\n") {
			t.Errorf("falta la línea %q", linea)
		}
	}
}

func TestLasSeriesDeNegocioExistenEnCeroDesdeElArranque(t *testing.T) {
	// Sin esto, rate() no ve el primer cobro: la serie aparecería directamente en 1
	tieneLineas(t, exposicion(t, Nuevas()),
		`ticketera_pagos_cobros_total{resultado="aprobado"} 0`,
		`ticketera_pagos_cobros_total{resultado="pendiente"} 0`,
		`ticketera_pagos_cobros_total{resultado="rechazado"} 0`,
		`ticketera_pagos_reversiones_total{resultado="revertido"} 0`,
		`ticketera_pagos_reversiones_total{resultado="sin_pago_aprobado"} 0`,
		`ticketera_pagos_fallas_simuladas_total 0`,
		`ticketera_pagos_aprobados_tarde_total 0`,
		`ticketera_outbox_pendientes 0`,
		`ticketera_outbox_publicados_total{topico="pago-aprobado"} 0`,
		`ticketera_outbox_publicados_total{topico="pago-rechazado"} 0`)
}

func TestCuentaPagosNuevosYReversionesAplicadasNoRepeticiones(t *testing.T) {
	m := Nuevas()
	aprobado, rechazado := dominio.Pago{Estado: dominio.Aprobado}, dominio.Pago{Estado: dominio.Rechazado}

	m.Cobro(aplicacion.ResultadoCobro{Pago: aprobado, Creado: true})
	m.Cobro(aplicacion.ResultadoCobro{Pago: aprobado, Creado: false})
	m.Cobro(aplicacion.ResultadoCobro{Pago: rechazado, Creado: true})
	m.Cobro(aplicacion.ResultadoCobro{Pago: dominio.Pago{Estado: dominio.Pendiente}, Creado: true})
	m.Reversion(aplicacion.Reversion{Resultado: aplicacion.Revertido, Aplicada: true})
	m.Reversion(aplicacion.Reversion{Resultado: aplicacion.Revertido, Aplicada: false})
	m.Reversion(aplicacion.Reversion{Resultado: aplicacion.SinPagoAprobado})
	m.FallaSimulada()

	tieneLineas(t, exposicion(t, m),
		`ticketera_pagos_cobros_total{resultado="aprobado"} 1`,
		`ticketera_pagos_cobros_total{resultado="pendiente"} 1`,
		`ticketera_pagos_cobros_total{resultado="rechazado"} 1`,
		`ticketera_pagos_reversiones_total{resultado="revertido"} 1`,
		`ticketera_pagos_reversiones_total{resultado="sin_pago_aprobado"} 1`,
		`ticketera_pagos_fallas_simuladas_total 1`)
}

func TestMideLaOutboxYLosPagosTardios(t *testing.T) {
	m := Nuevas()
	m.OutboxPendientes(7)
	m.OutboxPendientes(3)
	m.OutboxPublicado("pago-aprobado")
	m.OutboxPublicado("pago-aprobado")
	m.AprobadosTarde(4)
	m.AprobadosTarde(0)

	tieneLineas(t, exposicion(t, m),
		`ticketera_outbox_pendientes 3`,
		`ticketera_outbox_publicados_total{topico="pago-aprobado"} 2`,
		`ticketera_outbox_publicados_total{topico="pago-rechazado"} 0`,
		`ticketera_pagos_aprobados_tarde_total 4`)
}
