package configuracion

import (
	"fmt"
	"log/slog"
	"maps"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"

	"ticketera/pagos/internal/dominio"
)

// minimas son las variables sin valor por defecto: las credenciales y la base.
var minimas = map[string]string{
	"POSTGRES_BASE": "pagos", "POSTGRES_USUARIO": "pagos", "POSTGRES_CONTRASENA": "clave-de-prueba",
}

func leerCon(cambios map[string]string) (Configuracion, error) {
	entorno := maps.Clone(minimas)
	maps.Copy(entorno, cambios)
	return Leer(func(nombre string) string { return entorno[nombre] })
}

func TestValoresPorDefecto(t *testing.T) {
	c, err := leerCon(nil)
	if err != nil {
		t.Fatal(err)
	}
	esperada := Configuracion{
		PuertoGRPC: 9090, PuertoMetricas: 8081,
		Base: Base{Host: "127.0.0.1", Puerto: 5432, Nombre: "pagos", Usuario: "pagos", Contrasena: "clave-de-prueba", Conexiones: 10},
		Modo: dominio.Aprobar, RetrasoTardio: 10*time.Minute + 30*time.Second, IntervaloTardios: 5 * time.Second,
		MaxConcurrencia: 64,
		Eventos: Eventos{Servidores: []string{"127.0.0.1:9092"}, RegistroURL: "http://127.0.0.1:8081", Intervalo: time.Second,
			Lote: 50, MaximoIntentos: 20, TiempoEnvio: 5 * time.Second},
	}
	if !reflect.DeepEqual(c, esperada) {
		t.Fatalf("configuración\n%+v\nse esperaba\n%+v", c, esperada)
	}
}

// Son los valores de charts/pagos/values.yaml y del ConfigMap plataforma-direcciones.
func TestLeeLasVariablesDelChart(t *testing.T) {
	c, err := leerCon(map[string]string{
		"POSTGRES_HOST": "postgres.datos.svc.cluster.local", "POSTGRES_PUERTO": "5433", "PAGOS_BD_CONEXIONES": "4",
		"TICKETERA_EVENTOS_SERVIDORES":      "kafka-1:9092, kafka-2:9092",
		"TICKETERA_EVENTOS_REGISTRO_URL":    "http://schema-registry.plataforma.svc.cluster.local:8081",
		"TICKETERA_EVENTOS_INTERVALO":       "250ms",
		"TICKETERA_EVENTOS_LOTE":            "20",
		"TICKETERA_EVENTOS_MAXIMO_INTENTOS": "3",
		"TICKETERA_EVENTOS_TIEMPO_ENVIO":    "2s",
		"PAGOS_MODO":                        "APROBAR_TARDE",
		"PAGOS_RETRASO_TARDIO":              "1m",
		"PAGOS_INTERVALO_TARDIOS":           "1s",
		"PAGOS_LATENCIA":                    "300ms",
		"PAGOS_FALLAS_PORCENTAJE":           "25",
		"PAGOS_MAX_CONCURRENCIA":            "8",
		"PAGOS_PUERTO_GRPC":                 "19090",
		"PAGOS_PUERTO_METRICAS":             "18081",
	})
	if err != nil {
		t.Fatal(err)
	}
	esperada := Configuracion{
		PuertoGRPC: 19090, PuertoMetricas: 18081,
		Base: Base{Host: "postgres.datos.svc.cluster.local", Puerto: 5433, Nombre: "pagos", Usuario: "pagos",
			Contrasena: "clave-de-prueba", Conexiones: 4},
		Modo: dominio.AprobarTarde, RetrasoTardio: time.Minute, IntervaloTardios: time.Second,
		Latencia: 300 * time.Millisecond, FallasPorcentaje: 25, MaxConcurrencia: 8,
		Eventos: Eventos{Servidores: []string{"kafka-1:9092", "kafka-2:9092"},
			RegistroURL: "http://schema-registry.plataforma.svc.cluster.local:8081", Intervalo: 250 * time.Millisecond,
			Lote: 20, MaximoIntentos: 3, TiempoEnvio: 2 * time.Second},
	}
	if !reflect.DeepEqual(c, esperada) {
		t.Fatalf("configuración\n%+v\nse esperaba\n%+v", c, esperada)
	}
}

func TestRechazaValoresImposiblesNombrandoLaVariable(t *testing.T) {
	for variable, valores := range map[string][]string{
		"POSTGRES_BASE":                     {""},
		"POSTGRES_USUARIO":                  {""},
		"POSTGRES_CONTRASENA":               {""},
		"POSTGRES_PUERTO":                   {"abc", "0", "65536"},
		"PAGOS_BD_CONEXIONES":               {"0", "-1"},
		"PAGOS_MODO":                        {"aprobar", "OTRO"},
		"PAGOS_RETRASO_TARDIO":              {"10", "-1s", "0s"},
		"PAGOS_INTERVALO_TARDIOS":           {"0s", "PT5S"},
		"PAGOS_LATENCIA":                    {"-1ms", "rápido"},
		"PAGOS_FALLAS_PORCENTAJE":           {"-1", "101", "50%"},
		"PAGOS_MAX_CONCURRENCIA":            {"0", "-5"},
		"PAGOS_PUERTO_GRPC":                 {"-1", "70000"},
		"PAGOS_PUERTO_METRICAS":             {"x"},
		"TICKETERA_EVENTOS_INTERVALO":       {"0s"},
		"TICKETERA_EVENTOS_LOTE":            {"0"},
		"TICKETERA_EVENTOS_MAXIMO_INTENTOS": {"0"},
		"TICKETERA_EVENTOS_TIEMPO_ENVIO":    {"0s"},
	} {
		for _, valor := range valores {
			if _, err := leerCon(map[string]string{variable: valor}); err == nil || !strings.Contains(err.Error(), variable) {
				t.Errorf("%s=%q: error = %v", variable, valor, err)
			}
		}
	}
}

func TestInformaTodosLosErroresJuntosYNuncaLaContrasena(t *testing.T) {
	_, err := leerCon(map[string]string{"PAGOS_MODO": "X", "PAGOS_MAX_CONCURRENCIA": "0", "POSTGRES_USUARIO": ""})
	if err == nil {
		t.Fatal("se aceptó una configuración imposible")
	}
	for _, variable := range []string{"PAGOS_MODO", "PAGOS_MAX_CONCURRENCIA", "POSTGRES_USUARIO"} {
		if !strings.Contains(err.Error(), variable) {
			t.Errorf("falta %s en: %v", variable, err)
		}
	}
	if strings.Contains(err.Error(), "clave-de-prueba") {
		t.Error("el error muestra la contraseña")
	}
}

func TestLaURLDeLaBaseSoportaCualquierContrasena(t *testing.T) {
	const dificil = `a:b@c/d?e#f%41 ñ'`
	c, err := leerCon(map[string]string{"POSTGRES_CONTRASENA": dificil, "POSTGRES_HOST": "postgres.datos"})
	if err != nil {
		t.Fatal(err)
	}
	leida, err := pgxpool.ParseConfig(c.Base.URL())
	if err != nil {
		t.Fatal("pgx no entiende la URL")
	}
	con := leida.ConnConfig
	if con.Password != dificil || con.Host != "postgres.datos" || con.Port != 5432 || con.Database != "pagos" ||
		con.User != "pagos" || leida.MaxConns != 10 || con.ConnectTimeout != 2*time.Second {
		t.Fatalf("host %s:%d base %s usuario %s conexiones %d espera %s", con.Host, con.Port, con.Database, con.User,
			leida.MaxConns, con.ConnectTimeout)
	}
}

func TestLaContrasenaNoSeImprime(t *testing.T) {
	c, err := leerCon(nil)
	if err != nil {
		t.Fatal(err)
	}
	var registro strings.Builder
	slog.New(slog.NewJSONHandler(&registro, nil)).Info("x", "configuracion", c)
	for _, texto := range []string{fmt.Sprintf("%v %+v %s", c, c, c.Base.Contrasena), registro.String()} {
		if strings.Contains(texto, "clave-de-prueba") {
			t.Errorf("se ve la contraseña: %s", texto)
		}
	}
}
