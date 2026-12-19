package relay

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/google/uuid"
)

var opciones = Opciones{Intervalo: time.Second, Lote: 3, MaximoIntentos: 2}

func TestPublicaEnOrdenYMarcaLasFilas(t *testing.T) {
	caso := nuevoCaso(t, 2)
	if seguir := caso.relay.ciclo(t.Context()); seguir {
		t.Error("un lote incompleto no debe pedir otro ciclo inmediato")
	}
	if got, want := caso.productor.enviados(), caso.ids(0, 1); !slices.Equal(got, want) {
		t.Fatalf("enviados %v, se esperaba %v", got, want)
	}
	for i, f := range caso.outbox.filas {
		if !f.publicada {
			t.Errorf("la fila %d sigue pendiente", i)
		}
	}
	if caso.medidor.pendientes != 2 || caso.medidor.publicados["pago-aprobado"] != 2 {
		t.Errorf("métricas: %+v", caso.medidor)
	}
	linea := caso.lineas("OK")[0]
	for campo, valor := range map[string]any{
		"modulo": "pagos", "operacion": "publicarEvento", "tabla": "pagos.outbox", "topico": "pago-aprobado",
		"clave": "reserva-0", "eventId": caso.ids(0)[0].String(), "correlationId": "compra-0",
		"particion": float64(1), "offset": float64(0),
	} {
		if linea[campo] != valor {
			t.Errorf("%s = %v, se esperaba %v", campo, linea[campo], valor)
		}
	}
	if strings.Contains(caso.bitacora.String(), "contenido-secreto") {
		t.Error("el contenido del evento no debe llegar al registro")
	}
}

func TestUnaCorrelacionInvalidaSeReemplazaAntesDeEnviar(t *testing.T) {
	caso := nuevoCaso(t, 1)
	caso.outbox.filas[0].evento.Correlacion = "con\nsalto"
	caso.relay.ciclo(t.Context())
	if id := caso.productor.eventos[0].Correlacion; id == "" || strings.Contains(id, "\n") {
		t.Fatalf("correlación enviada %q", id)
	}
}

// Si Kafka no acepta una fila, las siguientes esperan: adelantarlas cambiaría el orden de los eventos.
func TestUnaFallaDeEnvioCortaElLoteYSeReintentaConElMismoEventId(t *testing.T) {
	caso := nuevoCaso(t, 3)
	caso.productor.falla = func(e Evento) error {
		if e.ID == caso.ids(1)[0] {
			return errors.New("kafka no responde")
		}
		return nil
	}
	caso.relay.ciclo(t.Context())
	if got, want := caso.productor.enviados(), caso.ids(0, 1); !slices.Equal(got, want) {
		t.Fatalf("enviados %v, se esperaba %v", got, want)
	}
	f := caso.outbox.filas[1]
	if f.publicada || f.intentos != 1 || f.causa != "kafka no responde" || f.permanente {
		t.Fatalf("fila con falla: %+v", f)
	}
	if !caso.outbox.filas[0].publicada || caso.outbox.filas[2].intentos != 0 {
		t.Fatal("la primera fila debe quedar publicada y la tercera sin tocar")
	}
	if n := len(caso.lineas("ENVIO_FALLIDO")); n != 1 {
		t.Fatalf("%d líneas ENVIO_FALLIDO", n)
	}

	caso.productor.falla = nil
	caso.relay.ciclo(t.Context())
	if got, want := caso.productor.enviados(), caso.ids(0, 1, 1, 2); !slices.Equal(got, want) {
		t.Fatalf("enviados %v, se esperaba %v", got, want)
	}
}

// Una caída larga de Kafka no abandona eventos: solo las fallas permanentes tienen un máximo de intentos.
func TestUnaCaidaLargaDeKafkaNoAbandonaElEvento(t *testing.T) {
	caso := nuevoCaso(t, 1)
	caso.productor.falla = func(Evento) error { return errors.New("kafka no responde") }
	for range opciones.MaximoIntentos * 3 {
		caso.relay.ciclo(t.Context())
	}
	caso.productor.falla = nil
	caso.relay.ciclo(t.Context())
	if !caso.outbox.filas[0].publicada {
		t.Fatal("el evento se abandonó")
	}
}

func TestUnContenidoInvalidoNoDetieneALosDemasYSeAbandona(t *testing.T) {
	caso := nuevoCaso(t, 2)
	caso.productor.falla = func(e Evento) error {
		if e.ID == caso.ids(0)[0] {
			return &ErrorDeContenido{Motivo: "Falta el campo moneda"}
		}
		return nil
	}
	caso.relay.ciclo(t.Context())
	if !caso.outbox.filas[1].publicada {
		t.Fatal("la segunda fila debía publicarse")
	}
	if n := len(caso.lineas("CONTENIDO_INVALIDO")); n != 1 {
		t.Fatalf("%d líneas CONTENIDO_INVALIDO", n)
	}
	caso.relay.ciclo(t.Context())
	if n := len(caso.lineas("ABANDONADO")); n != 1 {
		t.Fatalf("%d líneas ABANDONADO", n)
	}
	enviados := len(caso.productor.enviados())
	caso.relay.ciclo(t.Context())
	if len(caso.productor.enviados()) != enviados {
		t.Fatal("una fila abandonada se volvió a intentar")
	}
}

// Al apagar, la fila en curso termina y queda marcada; las demás las toma otra réplica.
func TestAlApagarTerminaLaFilaEnCurso(t *testing.T) {
	caso := nuevoCaso(t, 3)
	ctx, apagar := context.WithCancel(t.Context())
	caso.productor.alEnviar = func(ctx context.Context) {
		apagar()
		if ctx.Err() != nil {
			t.Error("el envío en curso no debe cancelarse")
		}
	}
	if seguir := caso.relay.ciclo(ctx); seguir {
		t.Error("no debe pedir otro ciclo al apagar")
	}
	if n := len(caso.productor.enviados()); n != 1 {
		t.Fatalf("%d envíos después de apagar", n)
	}
	if !caso.outbox.filas[0].publicada || caso.outbox.filas[1].publicada {
		t.Fatal("solo la primera fila debía quedar publicada")
	}
}

func TestUnLoteCompletoSigueSinEsperarElIntervalo(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		caso := nuevoCaso(t, 7)
		ctx, apagar := context.WithCancel(t.Context())
		terminado := make(chan struct{})
		go func() { caso.relay.Ejecutar(ctx); close(terminado) }()

		synctest.Wait()
		if n := len(caso.productor.enviados()); n != 7 {
			t.Fatalf("%d enviados sin esperar; se esperaban los 7", n)
		}
		caso.outbox.agregar(caso.fila(7))
		synctest.Wait()
		if n := len(caso.productor.enviados()); n != 7 {
			t.Fatal("sin pendientes debe esperar el intervalo")
		}
		time.Sleep(opciones.Intervalo)
		synctest.Wait()
		if n := len(caso.productor.enviados()); n != 8 {
			t.Fatalf("%d enviados después del intervalo", n)
		}
		apagar()
		<-terminado
	})
}

// Un lote lleno de filas que no se pueden convertir no debe girar sin pausa.
func TestUnLoteConFallasEsperaElIntervalo(t *testing.T) {
	caso := nuevoCaso(t, 3)
	caso.productor.falla = func(Evento) error { return &ErrorDeContenido{Motivo: "no"} }
	if caso.relay.ciclo(t.Context()) {
		t.Fatal("un lote con fallas no debe pedir otro ciclo inmediato")
	}
}

func TestConLaBaseCaidaAvisaUnaVezYSeRecupera(t *testing.T) {
	caso := nuevoCaso(t, 1)
	caso.outbox.caida = errors.New("la base no responde")
	for range 3 {
		caso.relay.ciclo(t.Context())
	}
	if n := len(caso.lineas("EXCEPCION")); n != 1 {
		t.Fatalf("%d avisos de base caída", n)
	}
	caso.outbox.caida = nil
	caso.relay.ciclo(t.Context())
	if !caso.outbox.filas[0].publicada {
		t.Fatal("no se recuperó")
	}
	caso.outbox.caida = errors.New("otra caída")
	caso.relay.ciclo(t.Context())
	if n := len(caso.lineas("EXCEPCION")); n != 2 {
		t.Fatalf("una caída nueva también se avisa: %d líneas", n)
	}
}

// Un pánico tumbaría el proceso completo, con los cobros incluidos.
func TestUnPanicoNoTumbaElServicio(t *testing.T) {
	caso := nuevoCaso(t, 1)
	caso.productor.falla = func(Evento) error { panic("conversión imposible") }
	if caso.relay.ciclo(t.Context()) {
		t.Error("no debe seguir sin pausa")
	}
	if lineas := caso.lineas("EXCEPCION"); len(lineas) != 1 || !strings.Contains(lineas[0]["causa"].(string), "conversión imposible") {
		t.Fatalf("registro: %v", lineas)
	}
}

func TestRegistraElAtrasoYCuandoTermina(t *testing.T) {
	caso := nuevoCaso(t, 1)
	caso.relay.ciclo(t.Context())
	caso.relay.ciclo(t.Context())
	caso.relay.ciclo(t.Context())
	if len(caso.lineas("PENDIENTES")) != 1 || len(caso.lineas("SIN_PENDIENTES")) != 1 {
		t.Fatalf("registro:\n%s", caso.bitacora.String())
	}
	if caso.medidor.pendientes != 0 {
		t.Fatalf("pendientes = %d", caso.medidor.pendientes)
	}
}

// --- dobles de prueba ---

type caso struct {
	outbox    *outboxFalsa
	productor *productorFalso
	medidor   *medidorFalso
	bitacora  *bytes.Buffer
	relay     *Relay
}

func nuevoCaso(t *testing.T, filas int) *caso {
	t.Helper()
	c := &caso{outbox: &outboxFalsa{}, productor: &productorFalso{},
		medidor: &medidorFalso{publicados: map[string]int{}}, bitacora: &bytes.Buffer{}}
	for i := range filas {
		c.outbox.filas = append(c.outbox.filas, c.fila(i))
	}
	c.relay = Nuevo(c.outbox, c.productor, c.medidor, slog.New(slog.NewJSONHandler(c.bitacora, nil)), opciones)
	return c
}

func (c *caso) fila(i int) *fila {
	n := string(rune('0' + i))
	return &fila{evento: Evento{ID: uuid.NewSHA1(uuid.Nil, []byte(n)), Tipo: "PagoAprobado", Topico: "pago-aprobado",
		Clave: "reserva-" + n, Contenido: []byte(`{"x":"contenido-secreto"}`), Correlacion: "compra-" + n}}
}

func (c *caso) ids(indices ...int) []uuid.UUID {
	var ids []uuid.UUID
	for _, i := range indices {
		ids = append(ids, c.outbox.filas[i].evento.ID)
	}
	return ids
}

func (c *caso) lineas(resultado string) []map[string]any {
	var lineas []map[string]any
	for texto := range strings.Lines(c.bitacora.String()) {
		var linea map[string]any
		if json.Unmarshal([]byte(texto), &linea) == nil && linea["resultado"] == resultado {
			lineas = append(lineas, linea)
		}
	}
	return lineas
}

type fila struct {
	evento     Evento
	publicada  bool
	intentos   int
	causa      string
	permanente bool
}

// outboxFalsa imita las reglas de la tabla: qué está pendiente y que un error deshace el lote.
type outboxFalsa struct {
	mu    sync.Mutex
	filas []*fila
	caida error
}

func (o *outboxFalsa) agregar(f *fila) {
	o.mu.Lock()
	defer o.mu.Unlock()
	o.filas = append(o.filas, f)
}

func (o *outboxFalsa) pendientes(maximo int) []*fila {
	var r []*fila
	for _, f := range o.filas {
		if !f.publicada && (!f.permanente || f.intentos < maximo) {
			r = append(r, f)
		}
	}
	return r
}

func (o *outboxFalsa) Resumir(_ context.Context, maximo int) (Pendientes, error) {
	o.mu.Lock()
	defer o.mu.Unlock()
	return Pendientes{Cantidad: len(o.pendientes(maximo))}, o.caida
}

func (o *outboxFalsa) EnLote(_ context.Context, trabajo func(Lote) error) error {
	o.mu.Lock()
	defer o.mu.Unlock()
	return trabajo(o)
}

func (o *outboxFalsa) Bloquear(_ context.Context, limite, maximo int) ([]Evento, error) {
	var eventos []Evento
	for _, f := range o.pendientes(maximo) {
		if len(eventos) < limite {
			eventos = append(eventos, f.evento)
		}
	}
	return eventos, nil
}

func (o *outboxFalsa) buscar(id uuid.UUID) *fila {
	return o.filas[slices.IndexFunc(o.filas, func(f *fila) bool { return f.evento.ID == id })]
}

func (o *outboxFalsa) Publicado(ctx context.Context, id uuid.UUID) error {
	o.buscar(id).publicada = true
	return ctx.Err()
}

func (o *outboxFalsa) FallaTransitoria(_ context.Context, id uuid.UUID, causa string) error {
	f := o.buscar(id)
	f.intentos, f.causa, f.permanente = f.intentos+1, causa, false
	return nil
}

func (o *outboxFalsa) FallaPermanente(_ context.Context, id uuid.UUID, causa string) (int, error) {
	f := o.buscar(id)
	f.intentos, f.causa, f.permanente = f.intentos+1, causa, true
	return f.intentos, nil
}

type productorFalso struct {
	mu       sync.Mutex
	eventos  []Evento
	falla    func(Evento) error
	alEnviar func(context.Context)
}

func (p *productorFalso) Publicar(ctx context.Context, e Evento) (Confirmacion, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.eventos = append(p.eventos, e)
	if p.alEnviar != nil {
		p.alEnviar(ctx)
	}
	if p.falla != nil {
		if err := p.falla(e); err != nil {
			return Confirmacion{}, err
		}
	}
	return Confirmacion{Particion: 1, Offset: int64(len(p.eventos) - 1)}, nil
}

func (p *productorFalso) enviados() []uuid.UUID {
	p.mu.Lock()
	defer p.mu.Unlock()
	var ids []uuid.UUID
	for _, e := range p.eventos {
		ids = append(ids, e.ID)
	}
	return ids
}

type medidorFalso struct {
	pendientes int
	publicados map[string]int
}

func (m *medidorFalso) OutboxPendientes(n int)        { m.pendientes = n }
func (m *medidorFalso) OutboxPublicado(topico string) { m.publicados[topico]++ }
