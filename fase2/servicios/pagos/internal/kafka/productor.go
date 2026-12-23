package kafka

import (
	"context"
	"fmt"
	"slices"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"

	"ticketera/pagos/internal/correlacion"
	"ticketera/pagos/internal/relay"
	"ticketera/pagos/internal/trazas"
)

// cabeceraDelEvento repite el eventId para que el consumidor descarte repetidos sin leer el valor.
const cabeceraDelEvento = "eventId"

// Opciones del productor; son las de ticketera.eventos en el monolito.
type Opciones struct {
	Servidores  []string
	RegistroURL string
	// Plazo es cuánto espera cada evento, contando la consulta del esquema.
	Plazo time.Duration
}

// Productor envía eventos de uno en uno y espera la confirmación de Kafka.
type Productor struct {
	cliente  *kgo.Client
	esquemas *esquemasAvro
	plazo    time.Duration
}

var _ relay.Productor = (*Productor)(nil)

// Nuevo valida la configuración. No se conecta: si Kafka está caído, el servicio arranca igual y sigue cobrando.
func Nuevo(o Opciones) (*Productor, error) {
	esquemas, err := nuevosEsquemas(o.RegistroURL)
	if err != nil {
		return nil, err
	}
	return nuevo(o.Servidores, esquemas, o.Plazo)
}

func nuevo(servidores []string, esquemas *esquemasAvro, plazo time.Duration) (*Productor, error) {
	if len(servidores) == 0 || slices.Contains(servidores, "") {
		return nil, fmt.Errorf("la lista de servidores de Kafka no es válida: %q", servidores)
	}
	cliente, err := kgo.NewClient(
		kgo.SeedBrokers(servidores...),
		// Un nombre distinto del relay del monolito (ticketera-relay), como pide el ADR-008
		kgo.ClientID("ticketera-pagos"),
		// acks=all y escritura idempotente; con min.insync.replicas=2 el mensaje queda en dos brokers
		kgo.RequiredAcks(kgo.AllISRAcks()),
		kgo.ProducerLinger(0),
		// Sin compresión, como el productor de la Fase 1: los mensajes pesan unos 200 bytes
		kgo.ProducerBatchCompression(kgo.NoCompression()),
		// Por defecto la librería no suelta un mensaje ya enviado hasta saber qué pasó con él. Aquí importa más respetar
		// el plazo, porque la transacción de la Outbox está abierta. Si el mensaje sí había llegado, el reintento lo
		// repite con el mismo eventId y los consumidores lo descartan
		kgo.AllowIdempotentProduceCancellation(),
	)
	if err != nil {
		return nil, err
	}
	return &Productor{cliente: cliente, esquemas: esquemas, plazo: plazo}, nil
}

// Publicar envía el evento con la clave de la fila y espera la confirmación, como máximo el plazo.
func (p *Productor) Publicar(ctx context.Context, evento relay.Evento) (relay.Confirmacion, error) {
	ctx, cancelar := context.WithTimeout(ctx, p.plazo)
	defer cancelar()
	valor, err := p.esquemas.convertir(ctx, evento)
	if err != nil {
		return relay.Confirmacion{}, err
	}
	mensaje, err := p.cliente.ProduceSync(ctx, &kgo.Record{
		Topic: evento.Topico,
		Key:   []byte(evento.Clave),
		Value: valor,
		Headers: append([]kgo.RecordHeader{
			{Key: correlacion.Clave, Value: []byte(evento.Correlacion)},
			{Key: cabeceraDelEvento, Value: []byte(evento.ID.String())},
		}, cabeceraDeTraza(ctx)...),
	}).First()
	if err != nil {
		return relay.Confirmacion{}, fmt.Errorf("Kafka no confirmó el evento: %w", err)
	}
	return relay.Confirmacion{Particion: mensaje.Partition, Offset: mensaje.Offset}, nil
}

// cabeceraDeTraza lleva el traceparent del envío. Sin traza no hay header: uno vacío no es válido para el estándar.
func cabeceraDeTraza(ctx context.Context) []kgo.RecordHeader {
	traceparent := trazas.De(ctx)
	if traceparent == "" {
		return nil
	}
	return []kgo.RecordHeader{{Key: trazas.Clave, Value: []byte(traceparent)}}
}

// Cerrar suelta las conexiones. Publicar espera cada confirmación, así que no queda nada por enviar.
func (p *Productor) Cerrar() {
	p.cliente.Close()
}
