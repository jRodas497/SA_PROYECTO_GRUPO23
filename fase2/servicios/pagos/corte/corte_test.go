// Package corte prueba los scripts que pasan los pagos del monolito a la base de este servicio.
package corte

import (
	"context"
	"fmt"
	"io"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/moby/moby/api/types/container"
	"github.com/testcontainers/testcontainers-go"
	tcexec "github.com/testcontainers/testcontainers-go/exec"
	tcpostgres "github.com/testcontainers/testcontainers-go/modules/postgres"

	"ticketera/pagos/internal/aplicacion"
	"ticketera/pagos/internal/dominio"
	"ticketera/pagos/internal/postgres"
)

const (
	fase2 = "../../../"

	claveMonolito = "clave-del-monolito"
	clavePagos    = "clave-de-pagos"
)

// Los scripts corren dentro de un PostgreSQL real. Las bases y los roles los crea el script de la plataforma, y las
// tablas del origen, la migración real del monolito: los permisos y el esquema son los del clúster.
//
// Necesita Docker: se omite con -short y también con PAGOS_BD_PRUEBA, que indica que no hay Docker (agente de Jenkins).
func TestElCorte(t *testing.T) {
	if testing.Short() || os.Getenv("PAGOS_BD_PRUEBA") != "" {
		t.Skip("prueba del corte con Docker")
	}
	servidor := nuevoServidor(t)

	t.Run("copia todo y el servicio sigue donde quedó el monolito", func(t *testing.T) {
		b := servidor.bases(t)
		aprobado, tardio := b.sembrarMonolito(t)

		b.debe(t, enOrigen("pausar_escrituras.sql"))
		b.debe(t, "/corte/copiar_pagos.sh")
		b.mismosDatos(t)

		// La Saga repite el cobro de una orden que ya cobró el monolito: es el mismo pago y no hay evento nuevo
		antes := b.eventos(t, b.destino)
		r, err := b.servicio(dominio.Aprobar).Ejecutar(t.Context(), solicitud(aprobado.OrdenID, aprobado.ReservaID))
		if err != nil || r.Creado || r.Pago.PagoID != aprobado.PagoID {
			t.Fatalf("cobro repetido: %+v, %v", r, err)
		}
		if n := b.eventos(t, b.destino); n != antes {
			t.Errorf("el cobro repetido agregó %d eventos", n-antes)
		}

		// El pago tardío que dejó pendiente el monolito lo aprueba el servicio
		n, err := aplicacion.NuevoAprobarPagosTardios(postgres.NuevoAlmacen(b.destino), time.Now).Ejecutar(t.Context())
		if err != nil || n != 1 {
			t.Fatalf("aprobó %d tardíos: %v", n, err)
		}
		if estado := b.estado(t, b.destino, tardio.OrdenID); estado != dominio.Aprobado {
			t.Errorf("tardío en %q", estado)
		}

		// Al relay le quedan el evento sin enviar del monolito y el del tardío, pero no el abandonado
		if p, err := postgres.NuevaOutbox(b.destino).Resumir(t.Context(), 20); err != nil || p.Cantidad != 2 {
			t.Errorf("pendientes %+v, %v", p, err)
		}
	})

	t.Run("en pausa nadie cobra, pero los eventos siguen saliendo", func(t *testing.T) {
		b := servidor.bases(t)
		b.sembrarMonolito(t)
		b.debe(t, enOrigen("pausar_escrituras.sql"))
		for _, sentencia := range []string{
			insertarPago(nuevoPago(dominio.Aprobado)),
			"UPDATE pagos.pagos SET estado = 'REVERTIDO' WHERE estado = 'APROBADO'",
			"DELETE FROM pagos.pagos",
			"TRUNCATE pagos.pagos",
		} {
			if _, err := b.origen.Exec(t.Context(), sentencia); err == nil || !strings.Contains(err.Error(), "pausadas por el corte") {
				t.Errorf("%.30s…: %v", sentencia, err)
			}
		}
		b.sql(t, b.origen, "UPDATE pagos.outbox SET publicado_en = now() WHERE publicado_en IS NULL")

		b.debe(t, enOrigen("pausar_escrituras.sql")) // repetirla no falla
		b.debe(t, enOrigen("reanudar_escrituras.sql"))
		b.debe(t, enOrigen("reanudar_escrituras.sql"))
		b.sql(t, b.origen, insertarPago(nuevoPago(dominio.Aprobado)))
	})

	t.Run("la pausa espera al cobro que ya empezó", func(t *testing.T) {
		b := servidor.bases(t)
		enCurso := nuevoPago(dominio.Aprobado)
		tx, err := b.origen.Begin(t.Context())
		exigir(t, err)
		defer func() { _ = tx.Rollback(context.Background()) }()
		_, err = tx.Exec(t.Context(), insertarPago(enCurso))
		exigir(t, err)

		pausada := make(chan string, 1)
		go func() {
			_, salida := b.correr(enOrigen("pausar_escrituras.sql"))
			pausada <- salida
		}()
		select {
		case salida := <-pausada:
			t.Fatalf("no esperó al cobro en curso: %s", salida)
		case <-time.After(time.Second):
		}
		exigir(t, tx.Commit(t.Context()))
		<-pausada
		b.debe(t, "/corte/copiar_pagos.sh")
		b.mismosDatos(t)
		if b.estado(t, b.destino, enCurso.OrdenID) != dominio.Aprobado {
			t.Error("la copia perdió el cobro en curso")
		}
	})

	t.Run("se puede ensayar varias veces antes del corte", func(t *testing.T) {
		b := servidor.bases(t)
		aprobado, _ := b.sembrarMonolito(t)
		b.debe(t, "/corte/copiar_pagos.sh")

		for _, cambio := range []string{
			insertarPago(nuevoPago(dominio.Aprobado)),
			"UPDATE pagos.pagos SET estado = 'REVERTIDO', actualizado_en = now() WHERE orden_id = '" + aprobado.OrdenID.String() + "'",
			"UPDATE pagos.pagos SET reserva_id = gen_random_uuid()",                    // mismos conteos y mismo dinero
			"UPDATE pagos.outbox SET payload = '{}' WHERE correlation_id = 'compra-1'", // mismo número de eventos
		} {
			b.sql(t, b.origen, cambio)
			if b.comparar(t) {
				t.Errorf("la comparación no vio %.50s…", cambio)
			}
			b.debe(t, "/corte/copiar_pagos.sh")
			b.mismosDatos(t)
		}
	})

	t.Run("no pisa lo que ya escribió el servicio", func(t *testing.T) {
		for nombre, escribir := range map[string]func(*testing.T, *bases, uuid.UUID){
			"un cobro nuevo": func(t *testing.T, b *bases, _ uuid.UUID) {
				_, err := b.servicio(dominio.Aprobar).Ejecutar(t.Context(), solicitud(uuid.New(), uuid.New()))
				exigir(t, err)
			},
			"un cobro tardío, que aún no tiene evento": func(t *testing.T, b *bases, _ uuid.UUID) {
				_, err := b.servicio(dominio.AprobarTarde).Ejecutar(t.Context(), solicitud(uuid.New(), uuid.New()))
				exigir(t, err)
			},
			"una reversión": func(t *testing.T, b *bases, orden uuid.UUID) {
				_, err := aplicacion.NuevoRevertirPago(postgres.NuevoAlmacen(b.destino), time.Now).Ejecutar(t.Context(), orden)
				exigir(t, err)
			},
		} {
			t.Run(nombre, func(t *testing.T) {
				b := servidor.bases(t)
				aprobado, _ := b.sembrarMonolito(t)
				b.debe(t, "/corte/copiar_pagos.sh")
				escribir(t, b, aprobado.OrdenID)
				antes := b.huella(t, b.destino)

				codigo, salida := b.correr("/corte/copiar_pagos.sh")
				if codigo == 0 || !strings.Contains(salida, "no se copió nada") {
					t.Errorf("código %d: %s", codigo, salida)
				}
				if b.huella(t, b.destino) != antes {
					t.Error("la copia rechazada cambió el destino")
				}
			})
		}
	})

	t.Run("vuelta atrás con los cobros nuevos", func(t *testing.T) {
		b := servidor.bases(t)
		b.sembrarMonolito(t)
		b.debe(t, enOrigen("pausar_escrituras.sql"))
		b.debe(t, "/corte/copiar_pagos.sh")
		b.plataforma(t, "pagos revocar")
		if _, err := b.origen.Exec(t.Context(), "SELECT count(*) FROM pagos.pagos"); err == nil {
			t.Error("después del corte el monolito todavía lee los pagos")
		}
		nuevo, err := b.servicio(dominio.Aprobar).Ejecutar(t.Context(), solicitud(uuid.New(), uuid.New()))
		exigir(t, err)

		b.plataforma(t, "pagos restaurar")
		alReves := invertir + "/corte/copiar_pagos.sh"
		if codigo, salida := b.correr(alReves); codigo == 0 || !strings.Contains(salida, "pausadas por el corte") {
			t.Errorf("copió sobre una base en pausa: %d %s", codigo, salida)
		}
		b.debe(t, enOrigen("reanudar_escrituras.sql"))
		b.debe(t, alReves)
		b.mismosDatos(t)
		if b.estado(t, b.origen, nuevo.Pago.OrdenID) != dominio.Aprobado {
			t.Error("el monolito no recuperó el cobro nuevo: lo cobraría otra vez")
		}
	})

	t.Run("sin una variable no hace nada", func(t *testing.T) {
		b := servidor.bases(t)
		codigo, salida := b.correr("unset CORTE_DESTINO_CONTRASENA; /corte/copiar_pagos.sh")
		if codigo != 2 || !strings.Contains(salida, "CORTE_DESTINO_CONTRASENA") {
			t.Errorf("código %d: %s", codigo, salida)
		}
	})
}

// --- datos del monolito ---

func nuevoPago(estado dominio.EstadoPago) dominio.Pago {
	creado := time.Now().Add(-time.Minute).UTC()
	p := dominio.Pago{PagoID: uuid.New(), OrdenID: uuid.New(), ReservaID: uuid.New(), MontoCentavos: 45_000, Moneda: "GTQ",
		Estado: estado, CreadoEn: creado}
	switch estado {
	case dominio.Rechazado:
		p.Motivo = dominio.TarjetaRechazada
	case dominio.Pendiente:
		p.AprobarEn = creado.Add(time.Second)
	}
	return p
}

func insertarPago(p dominio.Pago) string {
	nulo := func(vacio bool, valor string) string {
		if vacio {
			return "NULL"
		}
		return "'" + valor + "'"
	}
	return fmt.Sprintf(`INSERT INTO pagos.pagos VALUES ('%s', '%s', '%s', %d, '%s', '%s', %s, %s, '%s', '%s')`,
		p.PagoID, p.OrdenID, p.ReservaID, p.MontoCentavos, p.Moneda, p.Estado, nulo(p.Motivo == dominio.SinMotivo, string(p.Motivo)),
		nulo(p.AprobarEn.IsZero(), p.AprobarEn.Format(time.RFC3339Nano)),
		p.CreadoEn.Format(time.RFC3339Nano), p.CreadoEn.Format(time.RFC3339Nano))
}

// sembrarMonolito deja un pago en cada estado y tres eventos: uno enviado, uno por enviar y uno abandonado.
func (b *bases) sembrarMonolito(t *testing.T) (aprobado, tardio dominio.Pago) {
	t.Helper()
	aprobado, tardio = nuevoPago(dominio.Aprobado), nuevoPago(dominio.Pendiente)
	for _, p := range []dominio.Pago{aprobado, tardio, nuevoPago(dominio.Rechazado), nuevoPago(dominio.Revertido)} {
		b.sql(t, b.origen, insertarPago(p))
	}
	const evento = `INSERT INTO pagos.outbox (id, tipo_evento, topico, clave, payload, correlation_id, publicado_en, intentos, ultimo_error)
		VALUES (gen_random_uuid(), 'PagoAprobado', 'pago-aprobado', $1, '{"motivo": "con \\ y ñ"}', $2, $3, $4, $5)`
	clave := aprobado.ReservaID.String()
	b.sql(t, b.origen, evento, clave, "compra-1", time.Now(), 0, nil)
	b.sql(t, b.origen, evento, clave, nil, nil, 3, "Kafka no respondió")
	b.sql(t, b.origen, evento, clave, "compra-3", nil, 20, "Error permanente: falta un campo")
	return aprobado, tardio
}

func solicitud(orden, reserva uuid.UUID) aplicacion.SolicitudDeCobro {
	return aplicacion.SolicitudDeCobro{OrdenID: orden, ReservaID: reserva, MontoCentavos: 45_000, Moneda: "GTQ"}
}

// --- el servidor y sus dos bases ---

type servidorDePrueba struct {
	contenedor *tcpostgres.PostgresContainer
	admin      string
}

type bases struct {
	servidor        *servidorDePrueba
	origen, destino *pgxpool.Pool // cada una con el usuario que tendrá en el clúster
}

func nuevoServidor(t *testing.T) *servidorDePrueba {
	t.Helper()
	ctx := context.Background()
	archivo := func(origen, destino string) testcontainers.ContainerFile {
		return testcontainers.ContainerFile{HostFilePath: origen, ContainerFilePath: destino, FileMode: 0o755}
	}
	c, err := tcpostgres.Run(ctx, "postgres:18.7-alpine", tcpostgres.WithUsername("postgres"), tcpostgres.WithPassword("admin"),
		tcpostgres.BasicWaitStrategies(),
		testcontainers.WithHostConfigModifier(func(h *container.HostConfig) { h.Memory = 256 << 20 }),
		testcontainers.WithFiles(
			archivo("copiar_pagos.sh", "/corte/copiar_pagos.sh"),
			archivo("pausar_escrituras.sql", "/corte/pausar_escrituras.sql"),
			archivo("reanudar_escrituras.sql", "/corte/reanudar_escrituras.sql"),
			archivo("equivalencia.sql", "/corte/equivalencia.sql"),
			archivo(fase2+"infra/datos/postgres/crear-bases.sh", "/crear-bases.sh"),
			archivo(fase2+"infra/datos/postgres/corte/corte.sh", "/corte.sh")))
	testcontainers.CleanupContainer(t, c)
	exigir(t, err)
	admin, err := c.ConnectionString(ctx, "sslmode=disable")
	exigir(t, err)
	return &servidorDePrueba{contenedor: c, admin: admin}
}

// bases deja las dos bases como antes del corte: la del monolito migrada por la Fase 1 y la del servicio, por el servicio.
func (s *servidorDePrueba) bases(t *testing.T) *bases {
	t.Helper()
	ctx := t.Context()
	b := &bases{servidor: s}
	admin, err := pgx.Connect(ctx, s.admin)
	exigir(t, err)
	defer func() { _ = admin.Close(ctx) }()
	for _, base := range []string{"ticketera", "pagos"} {
		_, err := admin.Exec(ctx, "DROP DATABASE IF EXISTS "+base+" WITH (FORCE)")
		exigir(t, err)
	}
	b.debe(t, "PGUSER=postgres CONTRASENA_MONOLITO="+claveMonolito+" CONTRASENA_INVENTARIO=b CONTRASENA_PAGOS="+clavePagos+
		" CONTRASENA_KEYCLOAK=d sh /crear-bases.sh")

	abrir := func(base, usuario, clave string) *pgxpool.Pool {
		config, err := pgxpool.ParseConfig(s.admin)
		exigir(t, err)
		config.ConnConfig.Database, config.ConnConfig.User, config.ConnConfig.Password = base, usuario, clave
		pool, err := pgxpool.NewWithConfig(context.Background(), config)
		exigir(t, err)
		t.Cleanup(pool.Close)
		return pool
	}
	b.origen = abrir("ticketera", "monolito", claveMonolito)
	b.destino = abrir("pagos", "pagos", clavePagos)

	v1, err := os.ReadFile(fase2 + "nucleo-aplicacion/src/main/resources/db/migration/pagos/V1__esquema_pagos.sql")
	exigir(t, err)
	b.sql(t, b.origen, string(v1))
	exigir(t, postgres.Migrar(ctx, b.destino))
	return b
}

func (b *bases) servicio(modo dominio.ModoDeCobro) *aplicacion.CobrarOrden {
	return aplicacion.NuevoCobrarOrden(postgres.NuevoAlmacen(b.destino), modo, time.Minute, time.Now)
}

func (b *bases) sql(t *testing.T, base *pgxpool.Pool, sentencia string, valores ...any) {
	t.Helper()
	if _, err := base.Exec(t.Context(), sentencia, valores...); err != nil {
		t.Fatalf("%.60s…: %v", sentencia, err)
	}
}

func (b *bases) eventos(t *testing.T, base *pgxpool.Pool) (n int) {
	t.Helper()
	exigir(t, base.QueryRow(t.Context(), "SELECT count(*) FROM pagos.outbox").Scan(&n))
	return n
}

func (b *bases) estado(t *testing.T, base *pgxpool.Pool, orden uuid.UUID) dominio.EstadoPago {
	t.Helper()
	p, _, err := postgres.NuevoAlmacen(base).BuscarPorOrden(t.Context(), orden)
	exigir(t, err)
	return p.Estado // vacío si no existe
}

// huella resume todas las columnas de las dos tablas, sin pasar por los scripts que se están probando.
func (b *bases) huella(t *testing.T, base *pgxpool.Pool) (texto string) {
	t.Helper()
	exigir(t, base.QueryRow(t.Context(), `SELECT concat(
		(SELECT string_agg(p::text, E'\n' ORDER BY pago_id) FROM pagos.pagos p), E'\n--\n',
		(SELECT string_agg(o::text, E'\n' ORDER BY id) FROM pagos.outbox o))`).Scan(&texto))
	return texto
}

func (b *bases) comparar(t *testing.T) bool {
	t.Helper()
	origen, destino := b.debe(t, enOrigen("equivalencia.sql")), b.debe(t, enDestino("equivalencia.sql"))
	return origen == destino
}

func (b *bases) mismosDatos(t *testing.T) {
	t.Helper()
	if !b.comparar(t) {
		t.Error("equivalencia.sql ve diferencias")
	}
	if o, d := b.huella(t, b.origen), b.huella(t, b.destino); o != d {
		t.Errorf("las filas no son iguales\norigen:\n%s\ndestino:\n%s", o, d)
	}
}

// --- la consola desde la que se hace el corte ---

const conexiones = `export CORTE_ORIGEN_HOST=$(hostname -i) CORTE_ORIGEN_BASE=ticketera CORTE_ORIGEN_USUARIO=monolito
export CORTE_ORIGEN_CONTRASENA=` + claveMonolito + `
export CORTE_DESTINO_HOST=$(hostname -i) CORTE_DESTINO_BASE=pagos CORTE_DESTINO_USUARIO=pagos
export CORTE_DESTINO_CONTRASENA=` + clavePagos + "\n"

// invertir es el paso de la vuelta atrás: el origen pasa a ser la base del servicio y el destino, la del monolito.
const invertir = `export CORTE_ORIGEN_BASE=pagos CORTE_ORIGEN_USUARIO=pagos CORTE_ORIGEN_CONTRASENA=` + clavePagos + `
export CORTE_DESTINO_BASE=ticketera CORTE_DESTINO_USUARIO=monolito CORTE_DESTINO_CONTRASENA=` + claveMonolito + "\n"

func conPsql(lado, archivo string) string {
	return fmt.Sprintf(`PGHOST=$CORTE_%[1]s_HOST PGDATABASE=$CORTE_%[1]s_BASE PGUSER=$CORTE_%[1]s_USUARIO \
		PGPASSWORD=$CORTE_%[1]s_CONTRASENA psql -X -v ON_ERROR_STOP=1 -f /corte/%[2]s`, lado, archivo)
}

func enOrigen(archivo string) string  { return conPsql("ORIGEN", archivo) }
func enDestino(archivo string) string { return conPsql("DESTINO", archivo) }

func (b *bases) correr(comando string) (int, string) {
	codigo, lector, err := b.servidor.contenedor.Exec(context.Background(), []string{"sh", "-c", conexiones + comando}, tcexec.Multiplexed())
	if err != nil {
		return -1, err.Error()
	}
	salida, _ := io.ReadAll(lector)
	return codigo, string(salida)
}

// debe corre un comando que tiene que salir bien y sin mostrar contraseñas.
func (b *bases) debe(t *testing.T, comando string) string {
	t.Helper()
	codigo, salida := b.correr(comando)
	if codigo != 0 {
		t.Fatalf("código %d de %.80s…\n%s", codigo, comando, salida)
	}
	if strings.Contains(salida, claveMonolito) || strings.Contains(salida, clavePagos) {
		t.Errorf("la salida muestra una contraseña:\n%s", salida)
	}
	return salida
}

// plataforma corre corte.sh como administrador, igual que con kubectl exec en el pod de PostgreSQL.
func (b *bases) plataforma(t *testing.T, argumentos string) {
	t.Helper()
	b.debe(t, "PGUSER=postgres sh /corte.sh "+argumentos)
}

func exigir(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}
