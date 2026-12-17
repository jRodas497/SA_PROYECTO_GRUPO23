package kafka

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/twmb/avro"

	"ticketera/pagos/internal/relay"
)

const contenidoAprobado = `{"eventId":"90000000-0000-4000-8000-000000000003","occurredAt":1800036002000,
	"reservaId":"20000000-0000-4000-8000-000000000003","ordenId":"10000000-0000-4000-8000-000000000003",
	"pagoId":"80000000-0000-4000-8000-000000000003","montoCentavos":80000,"moneda":"GTQ"}`

const contenidoRechazado = `{"eventId":"e","occurredAt":1,"reservaId":"r","ordenId":"o","pagoId":"p","motivo":"FONDOS_INSUFICIENTES"}`

// esquemaReal lee el .avsc que Plataforma registra en el clúster.
func esquemaReal(t *testing.T, evento string) string {
	t.Helper()
	texto, err := os.ReadFile("../../../../avro/" + evento + ".avsc")
	if err != nil {
		t.Fatal(err)
	}
	return string(texto)
}

// registroFalso responde como Schema Registry a GET /subjects/<sujeto>/versions/latest.
type registroFalso struct {
	esquemas map[string]string
	caido    atomic.Bool
	pedidos  atomic.Int32
}

func (r *registroFalso) ServeHTTP(w http.ResponseWriter, p *http.Request) {
	r.pedidos.Add(1)
	w.Header().Set("Content-Type", "application/vnd.schemaregistry.v1+json")
	if r.caido.Load() {
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	sujeto := strings.TrimSuffix(strings.TrimPrefix(p.URL.Path, "/subjects/"), "/versions/latest")
	esquema, hay := r.esquemas[sujeto]
	if p.Method != http.MethodGet || !hay {
		w.WriteHeader(http.StatusNotFound)
		_, _ = w.Write([]byte(`{"error_code":40401,"message":"Subject not found"}`))
		return
	}
	_ = json.NewEncoder(w).Encode(map[string]any{"subject": sujeto, "version": 1, "id": 258, "schema": esquema})
}

func conRegistro(t *testing.T, esquemas map[string]string) (*esquemasAvro, *registroFalso) {
	t.Helper()
	falso := &registroFalso{esquemas: esquemas}
	servidor := httptest.NewServer(falso)
	t.Cleanup(servidor.Close)
	e, err := nuevosEsquemas(servidor.URL)
	if err != nil {
		t.Fatal(err)
	}
	return e, falso
}

func registroReal(t *testing.T) (*esquemasAvro, *registroFalso) {
	return conRegistro(t, map[string]string{
		"pago-aprobado-value":  esquemaReal(t, "PagoAprobado"),
		"pago-rechazado-value": esquemaReal(t, "PagoRechazado"),
	})
}

func evento(tipo, topico, contenido string) relay.Evento {
	return relay.Evento{ID: uuid.New(), Tipo: tipo, Topico: topico, Clave: "reserva", Contenido: []byte(contenido)}
}

func TestConvierteConElFormatoDeConfluent(t *testing.T) {
	esquemas, falso := registroReal(t)
	valor, err := esquemas.convertir(t.Context(), evento("PagoAprobado", "pago-aprobado", contenidoAprobado))
	if err != nil {
		t.Fatal(err)
	}
	// Byte mágico 0 y el id del esquema en 4 bytes big endian: 258 = 0x0102
	if got := string(valor[:5]); got != "\x00\x00\x00\x01\x02" {
		t.Fatalf("encabezado % x", got)
	}
	var leido struct {
		EventID       string `avro:"eventId"`
		OccurredAt    int64  `avro:"occurredAt"`
		ReservaID     string `avro:"reservaId"`
		OrdenID       string `avro:"ordenId"`
		PagoID        string `avro:"pagoId"`
		MontoCentavos int64  `avro:"montoCentavos"`
		Moneda        string `avro:"moneda"`
	}
	resto, err := avro.MustParse(esquemaReal(t, "PagoAprobado")).Decode(valor[5:], &leido)
	if err != nil || len(resto) != 0 {
		t.Fatalf("al leer: %v, sobran %d bytes", err, len(resto))
	}
	if leido.EventID != "90000000-0000-4000-8000-000000000003" || leido.OccurredAt != 1800036002000 ||
		leido.ReservaID != "20000000-0000-4000-8000-000000000003" || leido.OrdenID != "10000000-0000-4000-8000-000000000003" ||
		leido.PagoID != "80000000-0000-4000-8000-000000000003" || leido.MontoCentavos != 80000 || leido.Moneda != "GTQ" {
		t.Fatalf("leído %+v", leido)
	}

	if _, err := esquemas.convertir(t.Context(), evento("PagoAprobado", "pago-aprobado", contenidoAprobado)); err != nil {
		t.Fatal(err)
	}
	if n := falso.pedidos.Load(); n != 1 {
		t.Fatalf("%d pedidos al registro; el esquema se debe guardar", n)
	}
}

func TestConvierteElMotivoDelRechazo(t *testing.T) {
	esquemas, _ := registroReal(t)
	valor, err := esquemas.convertir(t.Context(), evento("PagoRechazado", "pago-rechazado", contenidoRechazado))
	if err != nil {
		t.Fatal(err)
	}
	var leido map[string]any
	if _, err := avro.MustParse(esquemaReal(t, "PagoRechazado")).Decode(valor[5:], &leido); err != nil || leido["motivo"] != "FONDOS_INSUFICIENTES" {
		t.Fatalf("leído %v, %v", leido, err)
	}
}

// Son los casos de ConversorDeEventosTest: el conversor no adivina ni cambia tipos.
func TestUnContenidoQueNoCabeEnElEsquemaEsPermanente(t *testing.T) {
	esquemas, _ := registroReal(t)
	cambiar := func(de, a string) string {
		if !strings.Contains(contenidoAprobado, de) {
			t.Fatalf("%q no está en el contenido de prueba", de)
		}
		return strings.Replace(contenidoAprobado, de, a, 1)
	}
	casos := map[string]struct {
		evento relay.Evento
		motivo string
	}{
		"no es JSON":       {evento("PagoAprobado", "pago-aprobado", `{`), "no es un objeto JSON"},
		"sobra texto":      {evento("PagoAprobado", "pago-aprobado", contenidoAprobado+"{}"), "no es un objeto JSON"},
		"es un arreglo":    {evento("PagoAprobado", "pago-aprobado", `[]`), "no es un objeto JSON"},
		"es null":          {evento("PagoAprobado", "pago-aprobado", `null`), "no es un objeto JSON"},
		"falta un campo":   {evento("PagoAprobado", "pago-aprobado", cambiar(`,"moneda":"GTQ"`, "")), "Falta el campo moneda"},
		"campo en null":    {evento("PagoAprobado", "pago-aprobado", cambiar(`"GTQ"`, "null")), "Falta el campo moneda"},
		"texto por número": {evento("PagoAprobado", "pago-aprobado", cambiar("80000,", `"80000",`)), "montoCentavos debe ser un entero"},
		"con decimales":    {evento("PagoAprobado", "pago-aprobado", cambiar("80000,", "800.5,")), "montoCentavos debe ser un entero"},
		"fuera de rango":   {evento("PagoAprobado", "pago-aprobado", cambiar("80000,", "9223372036854775808,")), "montoCentavos debe ser un entero"},
		"número por texto": {evento("PagoAprobado", "pago-aprobado", cambiar(`"GTQ"`, "320")), "moneda debe ser texto"},
		"motivo ajeno": {evento("PagoRechazado", "pago-rechazado", strings.Replace(contenidoRechazado, "FONDOS_INSUFICIENTES", "OTRO", 1)),
			"motivo debe ser uno de"},
		"tópico de otro evento": {evento("PagoRechazado", "pago-aprobado", contenidoRechazado), "no corresponde al evento PagoRechazado"},
	}
	for nombre, caso := range casos {
		t.Run(nombre, func(t *testing.T) {
			_, err := esquemas.convertir(t.Context(), caso.evento)
			var permanente *relay.ErrorDeContenido
			if !errors.As(err, &permanente) || !strings.Contains(permanente.Motivo, caso.motivo) {
				t.Fatalf("error = %v, se esperaba %q", err, caso.motivo)
			}
			if strings.Contains(err.Error(), "80000") || strings.Contains(err.Error(), "OTRO") {
				t.Fatalf("el error repite un valor del contenido: %v", err)
			}
		})
	}
}

// El registro caído o un esquema que aún no se registra se arreglan solos: el evento espera, no se abandona.
func TestLasFallasDelRegistroSonTransitorias(t *testing.T) {
	esquemas, falso := registroReal(t)
	var permanente *relay.ErrorDeContenido

	falso.caido.Store(true)
	ctx, cancelar := context.WithTimeout(t.Context(), 500*time.Millisecond)
	defer cancelar()
	inicio := time.Now()
	if _, err := esquemas.convertir(ctx, evento("PagoAprobado", "pago-aprobado", contenidoAprobado)); err == nil || errors.As(err, &permanente) {
		t.Fatalf("registro caído: %v", err)
	}
	if d := time.Since(inicio); d > 2*time.Second {
		t.Fatalf("tardó %s; debía respetar el plazo", d)
	}
	falso.caido.Store(false)

	if _, err := esquemas.convertir(t.Context(), evento("PagoAprobado", "sin-registrar", contenidoAprobado)); err == nil || errors.As(err, &permanente) {
		t.Fatalf("sujeto sin registrar: %v", err)
	}
	if _, err := esquemas.convertir(t.Context(), evento("PagoAprobado", "pago-aprobado", contenidoAprobado)); err != nil {
		t.Fatalf("no se recuperó: %v", err)
	}
}

// Un campo nuevo con valor por defecto es un cambio compatible del esquema: el servicio sigue publicando.
func TestUnCampoNuevoConValorPorDefectoNoRompeAlServicio(t *testing.T) {
	nuevo := strings.Replace(esquemaReal(t, "PagoAprobado"), `"fields": [`,
		`"fields": [{"name":"canal","type":"string","default":"web"},`, 1)
	esquemas, _ := conRegistro(t, map[string]string{"pago-aprobado-value": nuevo})
	valor, err := esquemas.convertir(t.Context(), evento("PagoAprobado", "pago-aprobado", contenidoAprobado))
	if err != nil {
		t.Fatal(err)
	}
	var leido map[string]any
	if _, err := avro.MustParse(nuevo).Decode(valor[5:], &leido); err != nil || leido["canal"] != "web" || leido["moneda"] != "GTQ" {
		t.Fatalf("leído %v, %v", leido, err)
	}
}
