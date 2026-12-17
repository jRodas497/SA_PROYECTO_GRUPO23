// Package metricas tiene las métricas Prometheus de Pagos: RED por método gRPC y los contadores de negocio del
// contrato (docs/contratos/pagos.md, sección 11). Ninguna etiqueta lleva ids de orden, reserva o asiento, porque
// cada valor distinto crea una serie nueva.
package metricas

import (
	"net/http"

	grpcprom "github.com/grpc-ecosystem/go-grpc-middleware/providers/prometheus"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"
	"github.com/prometheus/client_golang/prometheus/promhttp"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
)

// BucketsDeLatencia son los límites en segundos acordados para todos los servicios. Tienen que ser iguales en Java
// y en Go para poder sumar los histogramas.
var BucketsDeLatencia = []float64{0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10}

var resultadoDeCobro = map[dominio.EstadoPago]string{
	dominio.Aprobado: "aprobado", dominio.Rechazado: "rechazado", dominio.Pendiente: "pendiente",
}

var resultadoDeReversion = map[aplicacion.ResultadoReversion]string{
	aplicacion.Revertido: "revertido", aplicacion.SinPagoAprobado: "sin_pago_aprobado",
}

// Metricas agrupa las métricas del servicio en su propio registro, sin el registro global de la librería.
type Metricas struct {
	// RPC mide tasa, errores y duración de cada método gRPC.
	RPC *grpcprom.ServerMetrics

	registro         *prometheus.Registry
	cobros           *prometheus.CounterVec
	reversiones      *prometheus.CounterVec
	fallasSimuladas  prometheus.Counter
	aprobadosTarde   prometheus.Counter
	outboxPendientes prometheus.Gauge
	outboxPublicados *prometheus.CounterVec
}

// Nuevas crea y registra las métricas. Las series con etiquetas fijas empiezan en cero.
func Nuevas() *Metricas {
	m := &Metricas{
		RPC: grpcprom.NewServerMetrics(
			grpcprom.WithServerHandlingTimeHistogram(grpcprom.WithHistogramBuckets(BucketsDeLatencia))),
		registro: prometheus.NewRegistry(),
		cobros: prometheus.NewCounterVec(prometheus.CounterOpts{Name: "ticketera_pagos_cobros_total",
			Help: "Pagos creados por resultado; las llamadas repetidas no cuentan."}, []string{"resultado"}),
		reversiones: prometheus.NewCounterVec(prometheus.CounterOpts{Name: "ticketera_pagos_reversiones_total",
			Help: "Reversiones por resultado; repetir una reversión ya aplicada no cuenta."}, []string{"resultado"}),
		fallasSimuladas: prometheus.NewCounter(prometheus.CounterOpts{Name: "ticketera_pagos_fallas_simuladas_total",
			Help: "Llamadas que fallaron a propósito por PAGOS_FALLAS_PORCENTAJE."}),
		aprobadosTarde: prometheus.NewCounter(prometheus.CounterOpts{Name: "ticketera_pagos_aprobados_tarde_total",
			Help: "Pagos pendientes aprobados después del retraso (modo APROBAR_TARDE)."}),
		outboxPendientes: prometheus.NewGauge(prometheus.GaugeOpts{Name: "ticketera_outbox_pendientes",
			Help: "Eventos de la Outbox sin publicar. Todas las réplicas leen la misma tabla: se agrega con max."}),
		outboxPublicados: prometheus.NewCounterVec(prometheus.CounterOpts{Name: "ticketera_outbox_publicados_total",
			Help: "Eventos confirmados por Kafka, por tópico."}, []string{"topico"}),
	}
	for _, resultado := range resultadoDeCobro {
		m.cobros.WithLabelValues(resultado)
	}
	for _, resultado := range resultadoDeReversion {
		m.reversiones.WithLabelValues(resultado)
	}
	for _, topico := range []string{"pago-aprobado", "pago-rechazado"} {
		m.outboxPublicados.WithLabelValues(topico)
	}
	m.registro.MustRegister(m.RPC, m.cobros, m.reversiones, m.fallasSimuladas, m.aprobadosTarde, m.outboxPendientes,
		m.outboxPublicados, collectors.NewGoCollector(), collectors.NewProcessCollector(collectors.ProcessCollectorOpts{}))
	return m
}

// Cobro cuenta un pago nuevo. Una repetición no cobró nada, así que no cuenta.
func (m *Metricas) Cobro(r aplicacion.ResultadoCobro) {
	if r.Creado {
		m.cobros.WithLabelValues(resultadoDeCobro[r.Pago.Estado]).Inc()
	}
}

// Reversion cuenta un pago revertido por esta llamada, o un intento sin pago aprobado que revertir.
func (m *Metricas) Reversion(r aplicacion.Reversion) {
	if r.Aplicada || r.Resultado == aplicacion.SinPagoAprobado {
		m.reversiones.WithLabelValues(resultadoDeReversion[r.Resultado]).Inc()
	}
}

// FallaSimulada cuenta una falla inyectada.
func (m *Metricas) FallaSimulada() {
	m.fallasSimuladas.Inc()
}

// AprobadosTarde cuenta los pagos que aprobó una pasada de la tarea de tardíos.
func (m *Metricas) AprobadosTarde(cantidad int) {
	m.aprobadosTarde.Add(float64(cantidad))
}

// OutboxPendientes guarda cuántos eventos faltan por publicar.
func (m *Metricas) OutboxPendientes(cantidad int) {
	m.outboxPendientes.Set(float64(cantidad))
}

// OutboxPublicado cuenta un evento que Kafka confirmó.
func (m *Metricas) OutboxPublicado(topico string) {
	m.outboxPublicados.WithLabelValues(topico).Inc()
}

// Manejador atiende GET /metrics.
func (m *Metricas) Manejador() http.Handler {
	return promhttp.HandlerFor(m.registro, promhttp.HandlerOpts{})
}
