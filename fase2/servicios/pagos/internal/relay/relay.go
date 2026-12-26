// Package relay lleva a Kafka los eventos que los casos de uso dejaron en la Outbox. Sigue las reglas del publicador
// de la Fase 1 (ticketera.plataforma.outbox.PublicadorDeOutbox, ADR-006 y ADR-008):
//
//   - Entrega al menos una vez: la fila se marca después de que Kafka confirma. Si el proceso cae entre las dos cosas,
//     otra réplica la reenvía con el mismo eventId y los consumidores la descartan (ADR-005).
//   - Una falla de envío corta el lote, para no adelantar los eventos siguientes, y se reintenta sin límite.
//   - Un contenido que no cabe en su esquema Avro no se arregla reintentando: se abandona al llegar al máximo.
package relay

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"github.com/google/uuid"

	"ticketera/pagos/internal/correlacion"
	"ticketera/pagos/internal/trazas"
)

// Evento es una fila pendiente de la Outbox. Su ID es el eventId y no cambia entre reintentos.
type Evento struct {
	ID          uuid.UUID
	Tipo        string
	Topico      string
	Clave       string
	Contenido   []byte // JSON con los campos del esquema Avro
	Correlacion string
	Traza       string // traceparent de la llamada que lo creó, o "" si no se guardó
}

// Pendientes resume el atraso de la Outbox.
type Pendientes struct {
	Cantidad   int
	MasAntiguo time.Duration
}

// Confirmacion dice dónde guardó Kafka el mensaje.
type Confirmacion struct {
	Particion int32
	Offset    int64
}

// ErrorDeContenido es una falla permanente: el evento no cabe en su esquema y reintentarlo daría lo mismo.
type ErrorDeContenido struct{ Motivo string }

func (e *ErrorDeContenido) Error() string { return e.Motivo }

// Outbox es la tabla de eventos vista por el relay. Las filas abandonadas no cuentan como pendientes.
type Outbox interface {
	Resumir(ctx context.Context, maximoIntentos int) (Pendientes, error)
	// EnLote ejecuta el trabajo en una transacción; si devuelve error, se deshacen las marcas.
	EnLote(ctx context.Context, trabajo func(Lote) error) error
}

// Lote son las operaciones sobre las filas bloqueadas por una transacción.
type Lote interface {
	// Bloquear toma las filas más antiguas y se salta las que ya tiene otra réplica.
	Bloquear(ctx context.Context, limite, maximoIntentos int) ([]Evento, error)
	Publicado(ctx context.Context, id uuid.UUID) error
	FallaTransitoria(ctx context.Context, id uuid.UUID, causa string) error
	// FallaPermanente devuelve los intentos acumulados.
	FallaPermanente(ctx context.Context, id uuid.UUID, causa string) (int, error)
}

// Productor envía un evento a Kafka y espera la confirmación. Devuelve *ErrorDeContenido si el evento no se puede
// convertir; cualquier otro error se reintenta.
type Productor interface {
	Publicar(ctx context.Context, evento Evento) (Confirmacion, error)
}

// Medidor recibe las métricas del relay.
type Medidor interface {
	OutboxPendientes(cantidad int)
	OutboxPublicado(topico string)
}

// Opciones tiene los mismos parámetros que ticketera.eventos en el monolito.
type Opciones struct {
	Intervalo      time.Duration
	Lote           int
	MaximoIntentos int
}

// Relay publica la Outbox de Pagos. Cada réplica corre el suyo.
type Relay struct {
	outbox    Outbox
	productor Productor
	medidor   Medidor
	registro  *slog.Logger
	opciones  Opciones

	conAtraso bool
	fallando  bool
}

func Nuevo(outbox Outbox, productor Productor, medidor Medidor, registro *slog.Logger, o Opciones) *Relay {
	return &Relay{outbox: outbox, productor: productor, medidor: medidor, registro: registro.With("modulo", "pagos"),
		opciones: o}
}

// Ejecutar publica hasta que el contexto termine. Entre ciclos espera el intervalo, salvo que un lote haya salido
// completo: entonces sigue de inmediato, porque probablemente quedan más filas.
func (r *Relay) Ejecutar(ctx context.Context) {
	for {
		for r.ciclo(ctx) {
		}
		select {
		case <-time.After(r.opciones.Intervalo):
		case <-ctx.Done():
			return
		}
	}
}

// ciclo publica un lote y dice si conviene seguir sin esperar. Ninguna falla detiene los ciclos siguientes.
func (r *Relay) ciclo(ctx context.Context) (seguir bool) {
	defer func() {
		// Un pánico aquí tumbaría el proceso, y con él los cobros. La transacción ya se deshizo
		if p := recover(); p != nil {
			seguir = false
			r.avisarFalla(ctx, fmt.Errorf("pánico: %v", p))
		}
	}()
	if ctx.Err() != nil {
		return false
	}
	// Al apagar, la fila en curso tiene que terminar y quedar marcada; publicarLote revisa ctx entre fila y fila
	trabajo := context.WithoutCancel(ctx)

	pendientes, err := r.outbox.Resumir(trabajo, r.opciones.MaximoIntentos)
	if err != nil {
		r.avisarFalla(ctx, err)
		return false
	}
	r.informarAtraso(ctx, pendientes)
	if pendientes.Cantidad == 0 {
		r.fallando = false
		return false
	}

	publicados := 0
	err = r.outbox.EnLote(trabajo, func(lote Lote) error {
		var err error
		publicados, err = r.publicarLote(ctx, trabajo, lote)
		return err
	})
	if err != nil {
		r.avisarFalla(ctx, err)
		return false
	}
	r.fallando = false
	return publicados == r.opciones.Lote
}

// publicarLote publica en orden y devuelve cuántas filas salieron.
func (r *Relay) publicarLote(ctx, trabajo context.Context, lote Lote) (int, error) {
	eventos, err := lote.Bloquear(trabajo, r.opciones.Lote, r.opciones.MaximoIntentos)
	if err != nil {
		return 0, err
	}
	publicados := 0
	for _, evento := range eventos {
		if ctx.Err() != nil {
			return publicados, nil
		}
		evento.Correlacion = correlacion.AceptarONuevo(evento.Correlacion)

		inicio := time.Now()
		envio, span := trazas.IniciarEnvio(correlacion.Con(trabajo, evento.Correlacion), evento.Traza, evento.Topico, evento.Clave)
		confirmacion, err := r.productor.Publicar(envio, evento)
		trazas.Terminar(span, err)
		duracion := slog.Int64("duracionMs", time.Since(inicio).Milliseconds())

		var contenido *ErrorDeContenido
		switch {
		case errors.As(err, &contenido):
			if err := r.descartar(envio, lote, evento, contenido); err != nil {
				return publicados, err
			}
		case err != nil:
			r.linea(envio, slog.LevelError, "No se pudo publicar el evento: queda pendiente y se reintenta", evento,
				"ENVIO_FALLIDO", duracion, slog.String("causa", err.Error()))
			return publicados, lote.FallaTransitoria(trabajo, evento.ID, err.Error())
		default:
			r.medidor.OutboxPublicado(evento.Topico)
			if err := lote.Publicado(trabajo, evento.ID); err != nil {
				return publicados, err
			}
			publicados++
			r.linea(envio, slog.LevelInfo, "Evento publicado", evento, "OK", duracion,
				slog.Int("particion", int(confirmacion.Particion)), slog.Int64("offset", confirmacion.Offset))
		}
	}
	return publicados, nil
}

// descartar cuenta el intento y avisa con ERROR cuando la fila ya no se va a reintentar.
func (r *Relay) descartar(ctx context.Context, lote Lote, evento Evento, causa *ErrorDeContenido) error {
	intentos, err := lote.FallaPermanente(ctx, evento.ID, causa.Motivo)
	if err != nil {
		return err
	}
	campos := []slog.Attr{slog.Int("intentos", intentos), slog.String("causa", causa.Motivo)}
	if intentos >= r.opciones.MaximoIntentos {
		r.linea(ctx, slog.LevelError, "El evento deja de reintentarse", evento, "ABANDONADO", campos...)
	} else {
		r.linea(ctx, slog.LevelWarn, "El evento no se puede convertir a Avro", evento, "CONTENIDO_INVALIDO", campos...)
	}
	return nil
}

func (r *Relay) informarAtraso(ctx context.Context, p Pendientes) {
	r.medidor.OutboxPendientes(p.Cantidad)
	switch {
	case p.Cantidad > 0:
		r.registro.LogAttrs(ctx, slog.LevelInfo, "Outbox con eventos pendientes", slog.String("operacion", "revisarOutbox"),
			slog.String("resultado", "PENDIENTES"), slog.Int("cantidad", p.Cantidad),
			slog.Int64("antiguedadS", int64(p.MasAntiguo.Seconds())))
	case r.conAtraso:
		r.registro.LogAttrs(ctx, slog.LevelInfo, "Outbox sin pendientes", slog.String("operacion", "revisarOutbox"),
			slog.String("resultado", "SIN_PENDIENTES"))
	}
	r.conAtraso = p.Cantidad > 0
}

// avisarFalla registra la primera falla de una racha; con un ciclo por segundo, repetirla taparía lo demás.
func (r *Relay) avisarFalla(ctx context.Context, causa error) {
	if !r.fallando {
		r.registro.LogAttrs(ctx, slog.LevelError, "Falló el ciclo del relay de la Outbox",
			slog.String("operacion", "cicloDePublicacion"), slog.String("resultado", "EXCEPCION"),
			slog.String("causa", causa.Error()))
	}
	r.fallando = true
}

// linea registra lo que pasó con una fila, con su identidad y sin su contenido.
func (r *Relay) linea(ctx context.Context, nivel slog.Level, mensaje string, e Evento, resultado string, campos ...slog.Attr) {
	r.registro.LogAttrs(ctx, nivel, mensaje, append([]slog.Attr{
		slog.String("operacion", "publicarEvento"),
		slog.String("resultado", resultado),
		slog.String("tabla", "pagos.outbox"),
		slog.String("topico", e.Topico),
		slog.String("clave", e.Clave),
		slog.String("eventId", e.ID.String()),
		slog.String("correlationId", e.Correlacion),
	}, campos...)...)
}
