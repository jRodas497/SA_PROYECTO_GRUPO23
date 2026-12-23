package arranque

import (
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/moby/moby/api/types/container"
	"github.com/testcontainers/testcontainers-go"
	tcexec "github.com/testcontainers/testcontainers-go/exec"
	tcpostgres "github.com/testcontainers/testcontainers-go/modules/postgres"
	"github.com/testcontainers/testcontainers-go/network"
	"github.com/testcontainers/testcontainers-go/wait"
	"github.com/twmb/franz-go/pkg/kgo"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/metadata"

	pb "ticketera/pagos/gen/ticketerav1"
	"ticketera/pagos/internal/configuracion"
	"ticketera/pagos/internal/servidor"
)

// Esta prueba corre el servicio completo contra PostgreSQL, Kafka y Schema Registry reales, en las versiones del
// compose. Las bases, los tópicos y los esquemas los crean los mismos scripts que usa la plataforma.
//
// Necesita Docker: se omite con -short y también con PAGOS_BD_PRUEBA, que indica que no hay Docker (agente de Jenkins).
func TestElServicioCompleto(t *testing.T) {
	if testing.Short() || os.Getenv("PAGOS_BD_PRUEBA") != "" {
		t.Skip("prueba de punta a punta con Docker")
	}
	p := nuevaPlataforma(t)

	t.Run("arranca sin base y atiende cuando la base aparece", func(t *testing.T) {
		p.base.cortar()
		r := levantar(t, p.configuracion(t, nil))
		if s := r.salud(t, ""); s != healthpb.HealthCheckResponse_SERVING {
			t.Fatalf("liveness = %s", s)
		}
		if s := r.salud(t, servidor.ServicioDePagos); s != healthpb.HealthCheckResponse_NOT_SERVING {
			t.Fatalf("readiness = %s", s)
		}
		p.base.restablecer()
		esperar(t, "readiness con la base de vuelta", 20*time.Second, func() bool { return r.lista(t) })
	})

	t.Run("un cobro llega a Kafka una vez y Java lo puede leer", func(t *testing.T) {
		r := p.replicaLista(t, nil)
		orden, reserva := uuid.NewString(), uuid.NewString()
		for intento := range 3 {
			respuesta := r.cobrar(t, orden, reserva)
			if respuesta.Creado != (intento == 0) || respuesta.Pago.Estado != pb.EstadoPago_ESTADO_PAGO_APROBADO {
				t.Fatalf("intento %d: %v", intento, respuesta)
			}
		}
		mensaje := p.esperarMensajes(t, "pago-aprobado", reserva, 1)[0]
		if id := cabecera(mensaje, "x-correlation-id"); id != "compra-"+orden {
			t.Errorf("correlación %q", id)
		}
		// El relay publica después y en otro contexto: la traza sobrevive porque se guardó con el evento
		if tp := cabecera(mensaje, "traceparent"); !strings.HasPrefix(tp, "00-"+trazaDe(orden)+"-") || strings.Contains(tp, "00f067aa0ba902b7") {
			t.Errorf("traceparent %q; debía seguir la traza %s con el span del envío", tp, trazaDe(orden))
		}
		if !strings.Contains(r.registro.String(), `"trace_id":"`+trazaDe(orden)+`"`) {
			t.Error("ninguna línea del registro lleva el trace_id de la compra")
		}
		eventID := cabecera(mensaje, "eventId")
		if _, err := uuid.Parse(eventID); err != nil {
			t.Errorf("eventId %q", eventID)
		}
		// El lector oficial de Confluent, con el mismo deserializador que usan los consumidores del monolito
		texto := p.leerConJava(t, "pago-aprobado")
		for _, dato := range []string{eventID, `"ordenId":"` + orden + `"`, `"montoCentavos":45000`, `"moneda":"GTQ"`} {
			if !strings.Contains(texto, dato) {
				t.Errorf("el lector de Java no muestra %s en:\n%s", dato, texto)
			}
		}
		time.Sleep(500 * time.Millisecond)
		if n := len(p.mensajes("pago-aprobado", reserva)); n != 1 {
			t.Errorf("%d mensajes para un solo cobro", n)
		}
	})

	t.Run("un rechazo sale con su motivo", func(t *testing.T) {
		r := p.replicaLista(t, map[string]string{"PAGOS_MODO": "RECHAZAR_FONDOS"})
		orden, reserva := uuid.NewString(), uuid.NewString()
		if estado := r.cobrar(t, orden, reserva).Pago.Estado; estado != pb.EstadoPago_ESTADO_PAGO_RECHAZADO {
			t.Fatalf("estado %s", estado)
		}
		p.esperarMensajes(t, "pago-rechazado", reserva, 1)
		if texto := p.leerConJava(t, "pago-rechazado"); !strings.Contains(texto, `"motivo":"FONDOS_INSUFICIENTES"`) {
			t.Errorf("motivo ausente en:\n%s", texto)
		}
	})

	t.Run("un pago tardío se aprueba después del retraso", func(t *testing.T) {
		r := p.replicaLista(t, map[string]string{"PAGOS_MODO": "APROBAR_TARDE", "PAGOS_RETRASO_TARDIO": "1s",
			"PAGOS_INTERVALO_TARDIOS": "100ms"})
		orden, reserva := uuid.NewString(), uuid.NewString()
		if estado := r.cobrar(t, orden, reserva).Pago.Estado; estado != pb.EstadoPago_ESTADO_PAGO_PENDIENTE {
			t.Fatalf("estado %s", estado)
		}
		if n := len(p.mensajes("pago-aprobado", reserva)); n != 0 {
			t.Fatal("se publicó antes del retraso")
		}
		p.esperarMensajes(t, "pago-aprobado", reserva, 1)
		if !strings.Contains(r.exposicion(t), "\nticketera_pagos_aprobados_tarde_total 1\n") {
			t.Error("no se contó el pago tardío")
		}
	})

	for nombre, falla := range map[string]func(*puente){"cortado": (*puente).cortar, "mudo": (*puente).enmudecer} {
		t.Run("con Kafka "+nombre+" se sigue cobrando y el evento llega después", func(t *testing.T) {
			r := p.replicaLista(t, map[string]string{"TICKETERA_EVENTOS_TIEMPO_ENVIO": "1s"})
			p.esperarMensajes(t, "pago-aprobado", r.cobrarNuevo(t), 1) // deja abierta la conexión con Kafka

			falla(p.kafka)
			reserva := r.cobrarNuevo(t)
			esperar(t, "aviso de Kafka caído", 15*time.Second, func() bool {
				return strings.Contains(r.registro.String(), "ENVIO_FALLIDO")
			})
			if !strings.Contains(r.exposicion(t), "\nticketera_outbox_pendientes 1\n") {
				t.Error("el evento no figura como pendiente")
			}
			if !r.lista(t) {
				t.Error("Kafka caído no debe sacar al pod del servicio")
			}
			p.kafka.restablecer()

			mensajes := p.esperarMensajes(t, "pago-aprobado", reserva, 1)
			esperar(t, "Outbox vacía", 15*time.Second, func() bool {
				return strings.Contains(r.exposicion(t), "\nticketera_outbox_pendientes 0\n")
			})
			for _, m := range mensajes {
				if cabecera(m, "eventId") != cabecera(mensajes[0], "eventId") {
					t.Error("un reintento cambió el eventId: el consumidor no podría descartarlo")
				}
			}
		})
	}

	t.Run("dos réplicas publican cada evento una sola vez", func(t *testing.T) {
		const cobros = 60
		replicas := []*replica{p.replicaLista(t, nil), p.replicaLista(t, nil)}
		reservas := make([]string, cobros)
		var grupo sync.WaitGroup
		for i := range cobros {
			grupo.Go(func() { reservas[i] = replicas[i%2].cobrarNuevo(t) })
		}
		grupo.Wait()
		for _, reserva := range reservas {
			p.esperarMensajes(t, "pago-aprobado", reserva, 1)
		}
		time.Sleep(500 * time.Millisecond)
		for _, reserva := range reservas {
			if n := len(p.mensajes("pago-aprobado", reserva)); n != 1 {
				t.Errorf("reserva %s: %d mensajes", reserva, n)
			}
		}
		for i, r := range replicas {
			if !strings.Contains(r.registro.String(), `"message":"Evento publicado"`) {
				t.Errorf("la réplica %d no publicó nada", i)
			}
		}
	})

	t.Run("al apagarse termina la llamada en curso", func(t *testing.T) {
		r := p.replicaLista(t, map[string]string{"PAGOS_LATENCIA": "1s"})
		resultado := make(chan error, 1)
		go func() {
			ctx, cancelar := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancelar()
			_, err := pb.NewPagosServiceClient(r.conexion).CobrarOrden(ctx, solicitud(uuid.NewString(), uuid.NewString()))
			resultado <- err
		}()
		time.Sleep(300 * time.Millisecond)
		inicio := time.Now()
		if err := r.apagar(); err != nil {
			t.Errorf("al apagar: %v", err)
		}
		if err := <-resultado; err != nil {
			t.Errorf("la llamada en curso se cortó: %v", err)
		}
		if d := time.Since(inicio); d > 5*time.Second {
			t.Errorf("tardó %s en apagarse", d)
		}
	})
}

// --- el servicio visto desde la prueba ---

func solicitud(orden, reserva string) *pb.CobrarOrdenRequest {
	return &pb.CobrarOrdenRequest{OrdenId: orden, ReservaId: reserva, Monto: &pb.Dinero{Moneda: "GTQ", Centavos: 45_000}}
}

func (r *replica) cobrar(t *testing.T, orden, reserva string) *pb.CobrarOrdenResponse {
	t.Helper()
	ctx, cancelar := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancelar()
	ctx = metadata.AppendToOutgoingContext(ctx, "x-correlation-id", "compra-"+orden,
		"traceparent", "00-"+trazaDe(orden)+"-00f067aa0ba902b7-01")
	respuesta, err := pb.NewPagosServiceClient(r.conexion).CobrarOrden(ctx, solicitud(orden, reserva))
	if err != nil {
		t.Errorf("CobrarOrden: %v", err)
		return &pb.CobrarOrdenResponse{}
	}
	return respuesta
}

// cobrarNuevo cobra una orden nueva y devuelve su reserva, que es la clave del evento.
func (r *replica) cobrarNuevo(t *testing.T) string {
	t.Helper()
	reserva := uuid.NewString()
	r.cobrar(t, uuid.NewString(), reserva)
	return reserva
}

func (r *replica) lista(t *testing.T) bool {
	t.Helper()
	return r.salud(t, servidor.ServicioDePagos) == healthpb.HealthCheckResponse_SERVING
}

func (p *plataforma) replicaLista(t *testing.T, cambios map[string]string) *replica {
	t.Helper()
	r := levantar(t, p.configuracion(t, cambios))
	esperar(t, "réplica lista", 20*time.Second, func() bool { return r.lista(t) })
	return r
}

// --- la plataforma ---

const fase2 = "../../../../"

type plataforma struct {
	base, kafka *puente
	registro    testcontainers.Container
	registroURL string

	mu      sync.Mutex
	leidos  map[string][]*kgo.Record // por tópico y clave
	cliente *kgo.Client
}

func nuevaPlataforma(t *testing.T) *plataforma {
	t.Helper()
	ctx := context.Background()
	p := &plataforma{base: nuevoPuente(t), kafka: nuevoPuente(t), leidos: map[string][]*kgo.Record{}}

	red, err := network.New(ctx)
	exigir(t, "red", err)
	t.Cleanup(func() { _ = red.Remove(ctx) })
	conMemoria := func(megas int64) testcontainers.CustomizeRequestOption {
		return testcontainers.WithHostConfigModifier(func(h *container.HostConfig) { h.Memory = megas << 20 })
	}
	archivo := func(origen, destino string) testcontainers.ContainerFile {
		return testcontainers.ContainerFile{HostFilePath: fase2 + origen, ContainerFilePath: destino, FileMode: 0o755}
	}

	var grupo sync.WaitGroup
	grupo.Go(func() {
		c, err := tcpostgres.Run(ctx, "postgres:18.7-alpine", tcpostgres.WithUsername("postgres"),
			tcpostgres.WithPassword("admin"), tcpostgres.BasicWaitStrategies(), conMemoria(256),
			testcontainers.WithFiles(archivo("infra/datos/postgres/crear-bases.sh", "/crear-bases.sh")))
		testcontainers.CleanupContainer(t, c)
		if !comprobar(t, "PostgreSQL", err) {
			return
		}
		ejecutar(t, c, `PGUSER=postgres PGPASSWORD=admin CONTRASENA_MONOLITO=a CONTRASENA_INVENTARIO=b \
			CONTRASENA_PAGOS=clave-de-pagos CONTRASENA_KEYCLOAK=d sh /crear-bases.sh`)
		p.base.hacia(t, c, "5432/tcp")
	})
	grupo.Go(func() {
		c, err := testcontainers.Run(ctx, "apache/kafka:4.4.0", network.WithNetwork([]string{"kafka"}, red), conMemoria(1024),
			testcontainers.WithExposedPorts("29092/tcp"),
			testcontainers.WithFiles(archivo("infra/kafka/crear-topicos.sh", "/crear-topicos.sh"),
				archivo("infra/kafka/topicos.txt", "/topicos.txt")),
			testcontainers.WithEnv(map[string]string{
				"KAFKA_NODE_ID": "1", "KAFKA_PROCESS_ROLES": "broker,controller",
				"KAFKA_LISTENERS": "INTERNO://:9092,EXTERNO://:29092,CONTROLLER://:9093",
				// Kafka les dice a sus clientes que vuelvan por el puente, para poder cortarles la red
				"KAFKA_ADVERTISED_LISTENERS":             "INTERNO://kafka:9092,EXTERNO://" + p.kafka.direccion(),
				"KAFKA_LISTENER_SECURITY_PROTOCOL_MAP":   "INTERNO:PLAINTEXT,EXTERNO:PLAINTEXT,CONTROLLER:PLAINTEXT",
				"KAFKA_INTER_BROKER_LISTENER_NAME":       "INTERNO",
				"KAFKA_CONTROLLER_LISTENER_NAMES":        "CONTROLLER",
				"KAFKA_CONTROLLER_QUORUM_VOTERS":         "1@localhost:9093",
				"KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": "1",
				"KAFKA_HEAP_OPTS":                        "-Xms256m -Xmx512m",
			}),
			testcontainers.WithWaitStrategyAndDeadline(3*time.Minute, wait.ForLog("Kafka Server started")))
		testcontainers.CleanupContainer(t, c)
		if !comprobar(t, "Kafka", err) {
			return
		}
		p.kafka.hacia(t, c, "29092/tcp")
		ejecutar(t, c, `KAFKA_SERVIDOR=kafka:9092 TOPICOS_PARTICIONES=3 TOPICOS_REPLICAS=1 KAFKA_HEAP_OPTS=-Xmx128m \
			sh /crear-topicos.sh /topicos.txt`)

		p.registro, err = testcontainers.Run(ctx, "confluentinc/cp-schema-registry:8.4.1",
			network.WithNetwork([]string{"schema-registry"}, red), conMemoria(768), testcontainers.WithExposedPorts("8081/tcp"),
			testcontainers.WithFiles(archivo("infra/schema-registry/registrar_esquemas.py", "/registrar_esquemas.py"),
				archivo("avro", "/")),
			testcontainers.WithEnv(map[string]string{
				"SCHEMA_REGISTRY_HOST_NAME":                           "schema-registry",
				"SCHEMA_REGISTRY_LISTENERS":                           "http://0.0.0.0:8081",
				"SCHEMA_REGISTRY_KAFKASTORE_BOOTSTRAP_SERVERS":        "kafka:9092",
				"SCHEMA_REGISTRY_KAFKASTORE_TOPIC_REPLICATION_FACTOR": "1",
				"SCHEMA_REGISTRY_HEAP_OPTS":                           "-Xms128m -Xmx256m",
			}),
			testcontainers.WithWaitStrategyAndDeadline(3*time.Minute, wait.ForHTTP("/subjects").WithPort("8081/tcp")))
		testcontainers.CleanupContainer(t, p.registro)
		if !comprobar(t, "Schema Registry", err) {
			return
		}
		ejecutar(t, p.registro, "SCHEMA_REGISTRY_URL=http://localhost:8081 python3 /registrar_esquemas.py /avro")
		p.registroURL, err = p.registro.PortEndpoint(ctx, "8081/tcp", "http")
		comprobar(t, "dirección de Schema Registry", err)
	})
	grupo.Wait()
	if t.Failed() {
		t.FailNow()
	}

	p.cliente, err = kgo.NewClient(kgo.SeedBrokers(p.kafka.direccion()), kgo.ConsumeTopics("pago-aprobado", "pago-rechazado"),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()), kgo.FetchMaxWait(200*time.Millisecond))
	exigir(t, "consumidor", err)
	t.Cleanup(p.cliente.Close)
	go func() {
		for {
			lectura := p.cliente.PollFetches(ctx)
			if lectura.IsClientClosed() {
				return
			}
			lectura.EachRecord(func(m *kgo.Record) {
				p.mu.Lock()
				defer p.mu.Unlock()
				clave := m.Topic + "/" + string(m.Key)
				p.leidos[clave] = append(p.leidos[clave], m)
			})
		}
	}()
	return p
}

func (p *plataforma) configuracion(t *testing.T, cambios map[string]string) configuracion.Configuracion {
	t.Helper()
	_, puerto, _ := net.SplitHostPort(p.base.direccion())
	entorno := map[string]string{"POSTGRES_PUERTO": puerto, "POSTGRES_CONTRASENA": "clave-de-pagos",
		"TICKETERA_EVENTOS_SERVIDORES": p.kafka.direccion(), "TICKETERA_EVENTOS_REGISTRO_URL": p.registroURL}
	for variable, valor := range cambios {
		entorno[variable] = valor
	}
	return configuracionDe(t, entorno)
}

func (p *plataforma) mensajes(topico, clave string) []*kgo.Record {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.leidos[topico+"/"+clave]
}

func (p *plataforma) esperarMensajes(t *testing.T, topico, clave string, minimo int) []*kgo.Record {
	t.Helper()
	esperar(t, fmt.Sprintf("%d mensajes de %s en %s", minimo, clave, topico), 30*time.Second, func() bool {
		return len(p.mensajes(topico, clave)) >= minimo
	})
	return p.mensajes(topico, clave)
}

func (p *plataforma) leerConJava(t *testing.T, topico string) string {
	t.Helper()
	return ejecutar(t, p.registro, `SCHEMA_REGISTRY_HEAP_OPTS=-Xmx128m kafka-avro-console-consumer --bootstrap-server kafka:9092 \
		--topic `+topico+` --from-beginning --timeout-ms 8000 --property schema.registry.url=http://localhost:8081 \
		--property print.headers=true 2>&1`)
}

// trazaDe da a cada orden su propio trace id: un UUID sin guiones tiene los 32 dígitos que pide W3C.
func trazaDe(orden string) string { return strings.ReplaceAll(orden, "-", "") }

func cabecera(m *kgo.Record, nombre string) string {
	for _, c := range m.Headers {
		if c.Key == nombre {
			return string(c.Value)
		}
	}
	return ""
}

func exigir(t *testing.T, que string, err error) {
	t.Helper()
	if err != nil {
		t.Fatalf("%s: %v", que, err)
	}
}

// comprobar sirve desde otra goroutine, donde no se puede usar Fatal.
func comprobar(t *testing.T, que string, err error) bool {
	t.Helper()
	if err != nil {
		t.Errorf("%s: %v", que, err)
	}
	return err == nil
}

func ejecutar(t *testing.T, c testcontainers.Container, orden string) string {
	t.Helper()
	codigo, salida, err := c.Exec(context.Background(), []string{"sh", "-c", orden}, tcexec.Multiplexed())
	if err != nil {
		t.Errorf("%s: %v", orden, err)
		return ""
	}
	texto, _ := io.ReadAll(salida)
	if codigo != 0 {
		t.Errorf("salió con %d: %s\n%s", codigo, orden, texto)
	}
	return string(texto)
}

// --- el puente ---

// puente es un proxy TCP entre el servicio y un contenedor, para cortar la red en medio de la prueba.
type puente struct {
	escucha net.Listener

	mu         sync.Mutex
	destino    string
	cortado    bool
	mudo       bool
	conexiones []net.Conn
}

func nuevoPuente(t *testing.T) *puente {
	t.Helper()
	escucha, err := net.Listen("tcp", "127.0.0.1:0")
	exigir(t, "puente", err)
	p := &puente{escucha: escucha}
	t.Cleanup(func() { _ = escucha.Close(); p.cortar() })
	go func() {
		for {
			entrada, err := escucha.Accept()
			if err != nil {
				return
			}
			go p.unir(entrada)
		}
	}()
	return p
}

func (p *puente) direccion() string { return p.escucha.Addr().String() }

func (p *puente) hacia(t *testing.T, c testcontainers.Container, puerto string) {
	mapeado, err := c.MappedPort(context.Background(), puerto)
	if comprobar(t, "puerto "+puerto, err) {
		p.mu.Lock()
		defer p.mu.Unlock()
		p.destino = net.JoinHostPort("127.0.0.1", strconv.Itoa(int(mapeado.Num())))
	}
}

func (p *puente) unir(entrada net.Conn) {
	p.mu.Lock()
	destino, cortado := p.destino, p.cortado
	p.mu.Unlock()
	if cortado || destino == "" {
		_ = entrada.Close()
		return
	}
	salida, err := net.Dial("tcp", destino)
	if err != nil {
		_ = entrada.Close()
		return
	}
	p.mu.Lock()
	p.conexiones = append(p.conexiones, entrada, salida)
	p.mu.Unlock()
	go p.pasar(entrada, salida)
	p.pasar(salida, entrada)
}

// pasar copia en un sentido. Si el puente está mudo, lee y descarta: el otro lado nunca se entera.
func (p *puente) pasar(de, a net.Conn) {
	defer de.Close()
	defer a.Close()
	bloque := make([]byte, 32<<10)
	for {
		n, err := de.Read(bloque)
		if err != nil {
			return
		}
		p.mu.Lock()
		mudo := p.mudo
		p.mu.Unlock()
		if mudo {
			continue
		}
		if _, err := a.Write(bloque[:n]); err != nil {
			return
		}
	}
}

func (p *puente) cambiar(cortado, mudo, cerrar bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.cortado, p.mudo = cortado, mudo
	if cerrar {
		for _, c := range p.conexiones {
			_ = c.Close()
		}
		p.conexiones = nil
	}
}

func (p *puente) cortar()      { p.cambiar(true, false, true) }
func (p *puente) enmudecer()   { p.cambiar(false, true, false) }
func (p *puente) restablecer() { p.cambiar(false, false, true) }
