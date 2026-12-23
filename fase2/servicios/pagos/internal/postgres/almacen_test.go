package postgres

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"go.opentelemetry.io/otel/propagation"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/correlacion"
	"ticketera/pagos/internal/dominio"
	"ticketera/pagos/internal/relay"
)

// Pruebas de equivalencia con PagosJdbcTest de la Fase 1, más la lectura en UTC y el rollback de la Outbox.

var (
	ahora   = time.Date(2026, 12, 11, 21, 0, 0, 250_000_000, time.UTC)
	retraso = 630 * time.Second
)

// almacenNuevo es un Almacen sobre una base nueva y migrada.
func almacenNuevo(t *testing.T) (*Almacen, *pgxpool.Pool) {
	t.Helper()
	pool := migrada(t)
	return NuevoAlmacen(pool), pool
}

func pagoNuevo(t *testing.T, modo dominio.ModoDeCobro) dominio.Pago {
	t.Helper()
	p, err := dominio.Cobrar(uuid.New(), uuid.New(), uuid.New(), 45_000, "GTQ", modo, retraso, ahora)
	if err != nil {
		t.Fatal(err)
	}
	return p
}

// insertar guarda el pago en su propia transacción.
func insertar(t *testing.T, a *Almacen, p dominio.Pago) bool {
	t.Helper()
	var insertado bool
	err := a.Transaccion(context.Background(), func(u aplicacion.Unidad) (err error) {
		insertado, err = u.InsertarSiNoExiste(context.Background(), p)
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	return insertado
}

func buscar(t *testing.T, a *Almacen, ordenID uuid.UUID) (dominio.Pago, bool) {
	t.Helper()
	p, hay, err := a.BuscarPorOrden(context.Background(), ordenID)
	if err != nil {
		t.Fatal(err)
	}
	return p, hay
}

func enTransaccion(t *testing.T, a *Almacen, trabajo func(aplicacion.Unidad) (bool, error)) bool {
	t.Helper()
	var resultado bool
	err := a.Transaccion(context.Background(), func(u aplicacion.Unidad) (err error) {
		resultado, err = trabajo(u)
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	return resultado
}

func TestGuardaYLeeCadaTipoDePago(t *testing.T) {
	almacen, _ := almacenNuevo(t)
	for _, modo := range []dominio.ModoDeCobro{dominio.Aprobar, dominio.Rechazar, dominio.RechazarFondos,
		dominio.AprobarTarde} {
		pago := pagoNuevo(t, modo)
		if !insertar(t, almacen, pago) {
			t.Fatalf("modo %s: no se insertó", modo)
		}
		leido, hay := buscar(t, almacen, pago.OrdenID)
		// == compara también la zona horaria: la lectura tiene que devolver UTC, igual que el pago creado
		if !hay || leido != pago {
			t.Fatalf("modo %s: se leyó %+v; se esperaba %+v", modo, leido, pago)
		}
	}
	if _, hay := buscar(t, almacen, uuid.New()); hay {
		t.Fatal("una orden sin pago devolvió un pago")
	}
}

func TestUnaOrdenTieneUnSoloPago(t *testing.T) {
	almacen, _ := almacenNuevo(t)
	primero := pagoNuevo(t, dominio.Aprobar)
	insertar(t, almacen, primero)
	otro := primero
	otro.PagoID, otro.MontoCentavos = uuid.New(), 1

	if insertar(t, almacen, otro) {
		t.Fatal("se insertó un segundo pago para la misma orden")
	}
	if leido, _ := buscar(t, almacen, primero.OrdenID); leido != primero {
		t.Fatalf("el pago de la orden cambió: %+v", leido)
	}
}

func TestUnPagoPendienteSeApruebaUnaSolaVezCuandoLlegaSuHora(t *testing.T) {
	almacen, _ := almacenNuevo(t)
	ctx := context.Background()
	tarde := pagoNuevo(t, dominio.AprobarTarde)
	insertar(t, almacen, tarde)
	contiene := func(pagos []dominio.Pago) bool {
		for _, p := range pagos {
			if p.PagoID == tarde.PagoID {
				return true
			}
		}
		return false
	}

	antes, err1 := almacen.PendientesPorAprobar(ctx, ahora.Add(retraso-time.Second), 1000)
	justo, err2 := almacen.PendientesPorAprobar(ctx, ahora.Add(retraso), 1000)
	if err1 != nil || err2 != nil || contiene(antes) || !contiene(justo) {
		t.Fatalf("pendientes antes=%v justo=%v (%v, %v)", contiene(antes), contiene(justo), err1, err2)
	}
	aprobar := func(u aplicacion.Unidad) (bool, error) {
		return u.AprobarSiPendiente(ctx, tarde.PagoID, ahora.Add(retraso))
	}
	if !enTransaccion(t, almacen, aprobar) || enTransaccion(t, almacen, aprobar) {
		t.Fatal("se esperaba aprobar la primera vez y no la segunda")
	}
	if leido, _ := buscar(t, almacen, tarde.OrdenID); leido.Estado != dominio.Aprobado {
		t.Fatalf("estado %s; se esperaba APROBADO", leido.Estado)
	}
	if despues, _ := almacen.PendientesPorAprobar(ctx, ahora.Add(retraso), 1000); contiene(despues) {
		t.Fatal("un pago aprobado sigue en los pendientes")
	}
}

func TestSoloUnPagoAprobadoSeRevierte(t *testing.T) {
	almacen, _ := almacenNuevo(t)
	ctx := context.Background()
	aprobado, rechazado := pagoNuevo(t, dominio.Aprobar), pagoNuevo(t, dominio.Rechazar)
	insertar(t, almacen, aprobado)
	insertar(t, almacen, rechazado)
	revertir := func(orden uuid.UUID) func(aplicacion.Unidad) (bool, error) {
		return func(u aplicacion.Unidad) (bool, error) { return u.RevertirSiAprobado(ctx, orden, ahora) }
	}

	if !enTransaccion(t, almacen, revertir(aprobado.OrdenID)) ||
		enTransaccion(t, almacen, revertir(aprobado.OrdenID)) ||
		enTransaccion(t, almacen, revertir(rechazado.OrdenID)) {
		t.Fatal("solo la primera reversión del pago aprobado debía aplicarse")
	}
	if leido, _ := buscar(t, almacen, aprobado.OrdenID); leido.Estado != dominio.Revertido {
		t.Fatalf("estado %s; se esperaba REVERTIDO", leido.Estado)
	}
}

func TestLaOutboxGuardaLosEventosConLosCamposDeSusEsquemasAvro(t *testing.T) {
	almacen, pool := almacenNuevo(t)
	ctx := correlacion.Con(context.Background(), "correlacion-pagos")
	aprobado, rechazado := pagoNuevo(t, dominio.Aprobar), pagoNuevo(t, dominio.RechazarFondos)
	err := almacen.Transaccion(ctx, func(u aplicacion.Unidad) error {
		return errors.Join(u.Registrar(ctx, dominio.AprobadoDe(aprobado, ahora)),
			u.Registrar(ctx, dominio.RechazadoDe(rechazado, ahora)))
	})
	if err != nil {
		t.Fatal(err)
	}

	revisar := func(pago dominio.Pago, tipo, topico string) map[string]any {
		t.Helper()
		var tipoLeido, topicoLeido, clave, payloadTexto, correlacionLeida string
		var id uuid.UUID
		err := pool.QueryRow(ctx, `SELECT id, tipo_evento, topico, clave, payload::text, correlation_id
			FROM pagos.outbox WHERE payload->>'pagoId' = $1`, pago.PagoID.String()).
			Scan(&id, &tipoLeido, &topicoLeido, &clave, &payloadTexto, &correlacionLeida)
		if err != nil {
			t.Fatal(err)
		}
		if tipoLeido != tipo || topicoLeido != topico || clave != pago.ReservaID.String() ||
			correlacionLeida != "correlacion-pagos" {
			t.Fatalf("fila %s/%s clave=%s correlación=%s", tipoLeido, topicoLeido, clave, correlacionLeida)
		}
		var payload map[string]any
		if err := json.Unmarshal([]byte(payloadTexto), &payload); err != nil {
			t.Fatal(err)
		}
		if got, want := llaves(payload), camposDelEsquema(t, tipo); !iguales(got, want) {
			t.Fatalf("%s: el payload tiene %v y el .avsc %v", tipo, got, want)
		}
		if payload["ordenId"] != pago.OrdenID.String() || payload["eventId"] != id.String() {
			t.Fatalf("%s: ordenId o eventId no coinciden: %v", tipo, payload)
		}
		return payload
	}

	deAprobado := revisar(aprobado, "PagoAprobado", "pago-aprobado")
	if deAprobado["montoCentavos"] != float64(45_000) || deAprobado["moneda"] != "GTQ" ||
		deAprobado["occurredAt"] != float64(ahora.UnixMilli()) {
		t.Fatalf("payload de PagoAprobado: %v", deAprobado)
	}
	if deRechazado := revisar(rechazado, "PagoRechazado", "pago-rechazado"); deRechazado["motivo"] != "FONDOS_INSUFICIENTES" {
		t.Fatalf("payload de PagoRechazado: %v", deRechazado)
	}
}

func TestSinCorrelacionLaOutboxGeneraUna(t *testing.T) {
	almacen, pool := almacenNuevo(t)
	ctx := context.Background()
	pago := pagoNuevo(t, dominio.Aprobar)
	if err := almacen.Transaccion(ctx, func(u aplicacion.Unidad) error {
		return u.Registrar(ctx, dominio.AprobadoDe(pago, ahora))
	}); err != nil {
		t.Fatal(err)
	}
	var generada string
	if err := pool.QueryRow(ctx, "SELECT correlation_id FROM pagos.outbox").Scan(&generada); err != nil ||
		!correlacion.Valido(generada) {
		t.Fatalf("correlation_id %q (%v)", generada, err)
	}
}

func TestLaTrazaDelCobroViajaConElEventoYSeBorraAlPublicarlo(t *testing.T) {
	almacen, pool := almacenNuevo(t)
	const origen = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
	ctx := propagation.TraceContext{}.Extract(t.Context(), propagation.MapCarrier{"traceparent": origen})
	pago := pagoNuevo(t, dominio.Aprobar)
	if err := almacen.Transaccion(ctx, func(u aplicacion.Unidad) error {
		return u.Registrar(ctx, dominio.AprobadoDe(pago, ahora))
	}); err != nil {
		t.Fatal(err)
	}
	enLote(t, NuevaOutbox(pool), func(l relay.Lote) error {
		eventos, err := l.Bloquear(t.Context(), 1, maximoIntentos)
		if err != nil || len(eventos) != 1 || eventos[0].Traza != origen {
			t.Fatalf("eventos %+v, %v", eventos, err)
		}
		return l.Publicado(t.Context(), eventos[0].ID)
	})
	var quedan int
	if err := pool.QueryRow(t.Context(), "SELECT count(*) FROM pagos.outbox_trazas").Scan(&quedan); err != nil || quedan != 0 {
		t.Fatalf("quedan %d trazas (%v)", quedan, err)
	}
}

func TestUnaTransaccionConErrorNoDejaNiPagoNiEvento(t *testing.T) {
	almacen, pool := almacenNuevo(t)
	ctx := context.Background()
	pago := pagoNuevo(t, dominio.Aprobar)
	falla := errors.New("falla después de escribir")

	err := almacen.Transaccion(ctx, func(u aplicacion.Unidad) error {
		if _, err := u.InsertarSiNoExiste(ctx, pago); err != nil {
			return err
		}
		if err := u.Registrar(ctx, dominio.AprobadoDe(pago, ahora)); err != nil {
			return err
		}
		return falla
	})

	if !errors.Is(err, falla) {
		t.Fatalf("error %v; se esperaba la falla del trabajo", err)
	}
	var pagos, eventos int
	if err := pool.QueryRow(ctx, "SELECT (SELECT count(*) FROM pagos.pagos), (SELECT count(*) FROM pagos.outbox)").
		Scan(&pagos, &eventos); err != nil || pagos != 0 || eventos != 0 {
		t.Fatalf("quedaron %d pagos y %d eventos (%v)", pagos, eventos, err)
	}
}

func TestVeinteCobrosSimultaneosDeLaMismaOrdenDejanUnPagoYUnEvento(t *testing.T) {
	almacen, pool := almacenNuevo(t)
	ctx := context.Background()
	cobrar := aplicacion.NuevoCobrarOrden(almacen, dominio.Aprobar, retraso, func() time.Time { return ahora })
	solicitud := aplicacion.SolicitudDeCobro{OrdenID: uuid.New(), ReservaID: uuid.New(), MontoCentavos: 45_000,
		Moneda: "GTQ"}

	var wg sync.WaitGroup
	var mu sync.Mutex
	devueltos, creados := map[uuid.UUID]bool{}, 0
	for range 20 {
		wg.Go(func() {
			r, err := cobrar.Ejecutar(ctx, solicitud)
			mu.Lock()
			defer mu.Unlock()
			if err != nil {
				t.Errorf("cobro concurrente: %v", err)
				return
			}
			devueltos[r.Pago.PagoID] = true
			if r.Creado {
				creados++
			}
		})
	}
	wg.Wait()

	if len(devueltos) != 1 || creados != 1 {
		t.Fatalf("%d pagos distintos devueltos y %d creados; se esperaba 1 y 1", len(devueltos), creados)
	}
	var pagos, eventos int
	err := pool.QueryRow(ctx, `SELECT (SELECT count(*) FROM pagos.pagos WHERE orden_id = $1),
		(SELECT count(*) FROM pagos.outbox WHERE tipo_evento = 'PagoAprobado' AND payload->>'ordenId' = $2)`,
		solicitud.OrdenID, solicitud.OrdenID.String()).Scan(&pagos, &eventos)
	if err != nil || pagos != 1 || eventos != 1 {
		t.Fatalf("%d pagos y %d eventos en la base (%v); se esperaba 1 y 1", pagos, eventos, err)
	}
}

func camposDelEsquema(t *testing.T, tipo string) []string {
	t.Helper()
	contenido, err := os.ReadFile(filepath.Join("..", "..", "..", "..", "avro", tipo+".avsc"))
	if err != nil {
		t.Fatal(err)
	}
	var esquema struct {
		Fields []struct {
			Name string `json:"name"`
		} `json:"fields"`
	}
	if err := json.Unmarshal(contenido, &esquema); err != nil {
		t.Fatal(err)
	}
	var campos []string
	for _, f := range esquema.Fields {
		campos = append(campos, f.Name)
	}
	sort.Strings(campos)
	return campos
}

func llaves(m map[string]any) []string {
	var l []string
	for k := range m {
		l = append(l, k)
	}
	sort.Strings(l)
	return l
}

func iguales(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}
