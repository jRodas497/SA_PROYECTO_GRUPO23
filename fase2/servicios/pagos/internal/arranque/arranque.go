// Package arranque une las piezas de Pagos y controla su ciclo de vida: arrancar, migrar, atender y apagarse.
package arranque

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sync"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"google.golang.org/grpc"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/configuracion"
	"ticketera/pagos/internal/kafka"
	"ticketera/pagos/internal/metricas"
	"ticketera/pagos/internal/postgres"
	"ticketera/pagos/internal/relay"
	"ticketera/pagos/internal/servidor"
	"ticketera/pagos/internal/trazas"
)

const (
	// intervaloDeSalud es cada cuánto se consulta la base para la readiness.
	intervaloDeSalud = 2 * time.Second
	// esperaParaMigrar es la pausa entre intentos mientras la base no responde.
	esperaParaMigrar = 2 * time.Second
	// edadDeConexion obliga a los clientes a redescubrir réplicas; es menor que los 120 s de la venta flash para que
	// las réplicas nuevas del HPA alcancen a recibir carga.
	edadDeConexion = 30 * time.Second
	// plazoDeLlamadas es lo que tienen las llamadas en curso al apagar. El chart da 30 s en total: 5 de preStop, estos
	// 10 y lo que tarde el relay en terminar su evento (TICKETERA_EVENTOS_TIEMPO_ENVIO, 5 s).
	plazoDeLlamadas = 10 * time.Second
	// plazoDeTrazas es lo que se espera al Collector para entregar los últimos spans antes de salir.
	plazoDeTrazas = 3 * time.Second
)

// Escuchas son los puertos ya abiertos. Los abre quien llama, para que un puerto ocupado falle antes que nada.
type Escuchas struct {
	GRPC     net.Listener
	Metricas net.Listener
}

// Ejecutar corre el servicio hasta que el contexto termine (SIGTERM) o algo impida seguir.
//
// Los puertos atienden desde el principio, pero la readiness espera a la base y a sus migraciones. Kafka no cuenta
// para la readiness: si se cae, Pagos sigue cobrando y los eventos esperan en la Outbox.
func Ejecutar(ctx context.Context, c configuracion.Configuracion, escuchas Escuchas, registro *slog.Logger) error {
	cerrarTrazas, err := trazas.Iniciar(ctx, registro)
	if err != nil {
		return err
	}
	defer func() {
		limite, cancelar := context.WithTimeout(context.WithoutCancel(ctx), plazoDeTrazas)
		defer cancelar()
		_ = cerrarTrazas(limite)
	}()
	pool, err := pgxpool.New(ctx, c.Base.URL())
	if err != nil {
		// El error de pgx puede citar la URL, que lleva la contraseña
		return errors.New("la configuración de la base no es válida")
	}
	defer pool.Close()
	productor, err := kafka.Nuevo(kafka.Opciones{Servidores: c.Eventos.Servidores, RegistroURL: c.Eventos.RegistroURL,
		Plazo: c.Eventos.TiempoEnvio})
	if err != nil {
		return err
	}
	defer productor.Cerrar()

	almacen := postgres.NuevoAlmacen(pool)
	medidas := metricas.Nuevas()
	salud := servidor.NuevaSalud(almacen.Ping, registro)
	servidorGRPC := servidor.Nuevo(servidor.Opciones{
		Casos: servidor.Casos{
			Cobrar:    aplicacion.NuevoCobrarOrden(almacen, c.Modo, c.RetrasoTardio, time.Now),
			Consultar: aplicacion.NuevoConsultarPago(almacen),
			Revertir:  aplicacion.NuevoRevertirPago(almacen, time.Now),
		},
		Salud: salud, Metricas: medidas, Registro: registro, MaxConcurrencia: c.MaxConcurrencia,
		Pasarela:       servidor.Pasarela{Latencia: c.Latencia, FallasPorcentaje: c.FallasPorcentaje},
		EdadDeConexion: edadDeConexion,
	})
	rutas := http.NewServeMux()
	rutas.Handle("GET /metrics", medidas.Manejador())
	servidorHTTP := &http.Server{Handler: rutas, ReadHeaderTimeout: 5 * time.Second}

	// Las tareas tienen su propio contexto: siguen trabajando mientras terminan las llamadas en curso
	tareas, pararTareas := context.WithCancel(context.WithoutCancel(ctx))
	defer pararTareas()
	var grupo sync.WaitGroup
	fatal := make(chan error, 3)

	grupo.Go(func() {
		if err := servidorGRPC.Serve(escuchas.GRPC); err != nil {
			fatal <- fmt.Errorf("servidor gRPC: %w", err)
		}
	})
	grupo.Go(func() {
		if err := servidorHTTP.Serve(escuchas.Metricas); !errors.Is(err, http.ErrServerClosed) {
			fatal <- fmt.Errorf("servidor de métricas: %w", err)
		}
	})
	grupo.Go(func() {
		if err := migrar(tareas, pool, registro); err != nil {
			fatal <- err
			return
		}
		grupo.Go(func() { salud.Vigilar(tareas, intervaloDeSalud) })
		grupo.Go(func() {
			relay.Nuevo(postgres.NuevaOutbox(pool), productor, medidas, registro, relay.Opciones{
				Intervalo: c.Eventos.Intervalo, Lote: c.Eventos.Lote, MaximoIntentos: c.Eventos.MaximoIntentos,
			}).Ejecutar(tareas)
		})
		grupo.Go(func() {
			vigilarTardios(tareas, c.IntervaloTardios, aplicacion.NuevoAprobarPagosTardios(almacen, time.Now),
				medidas.AprobadosTarde, registro)
		})
	})
	registro.Info("Pagos arranca", "modulo", "pagos", "grpc", escuchas.GRPC.Addr().String(),
		"metricas", escuchas.Metricas.Addr().String(), "modo", string(c.Modo), "latencia", c.Latencia.String(),
		"fallasPorcentaje", c.FallasPorcentaje, "maxConcurrencia", c.MaxConcurrencia)

	select {
	case <-ctx.Done():
		err = nil
	case err = <-fatal:
	}

	registro.Info("Pagos se apaga", "modulo", "pagos")
	salud.Apagar()
	terminarLlamadas(servidorGRPC, plazoDeLlamadas)
	pararTareas()
	_ = servidorHTTP.Close()
	grupo.Wait()
	return err
}

// migrar insiste mientras la base no responda. Cualquier otra falla, como un SQL inválido, no se arregla esperando.
func migrar(ctx context.Context, pool *pgxpool.Pool, registro *slog.Logger) error {
	for avisado := false; ; avisado = true {
		err := postgres.Migrar(ctx, pool)
		switch {
		case err == nil:
			registro.Info("Base migrada", "modulo", "pagos")
			return nil
		case ctx.Err() != nil:
			return nil
		case !errors.Is(err, aplicacion.ErrBaseNoDisponible):
			return fmt.Errorf("migrar la base: %w", err)
		case !avisado:
			registro.Error("La base no responde: todavía no se puede migrar y se sigue intentando", "modulo", "pagos",
				"causa", err.Error())
		}
		select {
		case <-time.After(esperaParaMigrar):
		case <-ctx.Done():
			return nil
		}
	}
}

// terminarLlamadas deja de aceptar llamadas y espera a las que están en curso; al vencer el plazo las corta.
func terminarLlamadas(s *grpc.Server, plazo time.Duration) {
	corte := time.AfterFunc(plazo, s.Stop)
	defer corte.Stop()
	s.GracefulStop()
}
