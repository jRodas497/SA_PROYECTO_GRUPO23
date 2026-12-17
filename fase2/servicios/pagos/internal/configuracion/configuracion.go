// Package configuracion lee las variables de entorno del servicio. Los nombres POSTGRES_* y TICKETERA_EVENTOS_* son
// los del monolito (docs/acuerdos-infra.md, sección 8); los PAGOS_*, los del contrato (docs/contratos/pagos.md).
package configuracion

import (
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
	"time"

	"ticketera/pagos/internal/dominio"
)

// Configuracion es todo lo que se puede cambiar sin recompilar.
type Configuracion struct {
	PuertoGRPC     int
	PuertoMetricas int
	Base           Base

	Modo             dominio.ModoDeCobro
	RetrasoTardio    time.Duration
	IntervaloTardios time.Duration
	Latencia         time.Duration
	FallasPorcentaje int
	MaxConcurrencia  int

	Eventos Eventos
}

// Base es la conexión a la base propia de Pagos.
type Base struct {
	Host       string
	Puerto     int
	Nombre     string
	Usuario    string
	Contrasena Secreto
	Conexiones int
}

// Eventos configura el relay de la Outbox.
type Eventos struct {
	Servidores     []string
	RegistroURL    string
	Intervalo      time.Duration
	Lote           int
	MaximoIntentos int
	TiempoEnvio    time.Duration
}

// Secreto no se muestra al imprimirlo ni al registrarlo.
type Secreto string

func (Secreto) String() string               { return "***" }
func (Secreto) MarshalText() ([]byte, error) { return []byte("***"), nil }

// esperaDeConexion es cuánto se espera para abrir una conexión nueva con la base.
const esperaDeConexion = 2 * time.Second

// URL es la cadena de conexión para pgxpool. Lleva la contraseña: no se debe registrar.
func (b Base) URL() string {
	u := url.URL{Scheme: "postgres", Host: net.JoinHostPort(b.Host, strconv.Itoa(b.Puerto)), Path: "/" + b.Nombre,
		User: url.UserPassword(b.Usuario, string(b.Contrasena)),
		RawQuery: url.Values{
			"pool_max_conns":   {strconv.Itoa(b.Conexiones)},
			"connect_timeout":  {strconv.Itoa(int(esperaDeConexion.Seconds()))},
			"application_name": {"pagos"},
		}.Encode()}
	return u.String()
}

// Leer arma la configuración con la función que da cada variable (os.Getenv). Junta todos los errores, para
// corregirlos de una vez, y ninguno repite una contraseña.
func Leer(variable func(string) string) (Configuracion, error) {
	l := lector{variable: variable}
	c := Configuracion{
		PuertoGRPC:     l.entero("PAGOS_PUERTO_GRPC", 9090, 1, 65535),
		PuertoMetricas: l.entero("PAGOS_PUERTO_METRICAS", 8081, 1, 65535),
		Base: Base{
			Host:       l.texto("POSTGRES_HOST", "127.0.0.1"),
			Puerto:     l.entero("POSTGRES_PUERTO", 5432, 1, 65535),
			Nombre:     l.obligatoria("POSTGRES_BASE"),
			Usuario:    l.obligatoria("POSTGRES_USUARIO"),
			Contrasena: Secreto(l.obligatoria("POSTGRES_CONTRASENA")),
			Conexiones: l.entero("PAGOS_BD_CONEXIONES", 10, 1, 1000),
		},
		RetrasoTardio:    l.duracion("PAGOS_RETRASO_TARDIO", 10*time.Minute+30*time.Second, time.Nanosecond),
		IntervaloTardios: l.duracion("PAGOS_INTERVALO_TARDIOS", 5*time.Second, time.Nanosecond),
		Latencia:         l.duracion("PAGOS_LATENCIA", 0, 0),
		FallasPorcentaje: l.entero("PAGOS_FALLAS_PORCENTAJE", 0, 0, 100),
		MaxConcurrencia:  l.entero("PAGOS_MAX_CONCURRENCIA", 64, 1, 100_000),
		Eventos: Eventos{
			RegistroURL:    l.texto("TICKETERA_EVENTOS_REGISTRO_URL", "http://127.0.0.1:8081"),
			Intervalo:      l.duracion("TICKETERA_EVENTOS_INTERVALO", time.Second, time.Nanosecond),
			Lote:           l.entero("TICKETERA_EVENTOS_LOTE", 50, 1, 10_000),
			MaximoIntentos: l.entero("TICKETERA_EVENTOS_MAXIMO_INTENTOS", 20, 1, 1_000_000),
			TiempoEnvio:    l.duracion("TICKETERA_EVENTOS_TIEMPO_ENVIO", 5*time.Second, time.Nanosecond),
		},
	}
	for servidor := range strings.SplitSeq(l.texto("TICKETERA_EVENTOS_SERVIDORES", "127.0.0.1:9092"), ",") {
		c.Eventos.Servidores = append(c.Eventos.Servidores, strings.TrimSpace(servidor))
	}
	modo, err := dominio.ModoDesdeTexto(l.texto("PAGOS_MODO", string(dominio.Aprobar)))
	if err != nil {
		l.error("PAGOS_MODO", "debe ser APROBAR, RECHAZAR, RECHAZAR_FONDOS o APROBAR_TARDE")
	}
	c.Modo = modo
	return c, errors.Join(l.errores...)
}

// lector junta los errores en lugar de detenerse en el primero.
type lector struct {
	variable func(string) string
	errores  []error
}

func (l *lector) error(nombre, formato string, args ...any) {
	l.errores = append(l.errores, fmt.Errorf("%s %s", nombre, fmt.Sprintf(formato, args...)))
}

func (l *lector) texto(nombre, porDefecto string) string {
	if valor := l.variable(nombre); valor != "" {
		return valor
	}
	return porDefecto
}

func (l *lector) obligatoria(nombre string) string {
	valor := l.variable(nombre)
	if valor == "" {
		l.error(nombre, "es obligatoria")
	}
	return valor
}

func (l *lector) entero(nombre string, porDefecto, minimo, maximo int) int {
	valor, err := strconv.Atoi(l.texto(nombre, strconv.Itoa(porDefecto)))
	if err != nil || valor < minimo || valor > maximo {
		l.error(nombre, "debe ser un entero entre %d y %d", minimo, maximo)
	}
	return valor
}

func (l *lector) duracion(nombre string, porDefecto, minimo time.Duration) time.Duration {
	valor, err := time.ParseDuration(l.texto(nombre, porDefecto.String()))
	if err != nil || valor < minimo {
		l.error(nombre, "debe ser una duración positiva como 500ms, 5s o 10m30s")
	}
	return valor
}
