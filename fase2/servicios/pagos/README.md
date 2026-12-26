# Servicio de Pagos

Cobra, consulta y revierte el pago simulado de una orden. Es el módulo Pagos de la Fase 1 extraído a un servicio en Go con su propia base. El contrato está en [`docs/contratos/pagos.md`](../../docs/contratos/pagos.md) y los métodos en [`proto/pagos.proto`](../../proto/pagos.proto).

## Cómo funciona

```
monolito ──gRPC──> servidor ──> casos de uso ──> PostgreSQL (pagos.pagos + pagos.outbox)
                                                      │
                                                    relay ──Avro──> Kafka (pago-aprobado, pago-rechazado)
```

- El pago y su evento se guardan en la misma transacción. El relay publica el evento después y lo marca cuando Kafka confirma.
- Hay un solo pago por `orden_id`: repetir `CobrarOrden` devuelve el que ya existe.
- **Si se cae la base**, el pod deja de recibir tráfico, pero no se reinicia. Al arrancar sin base, espera y migra cuando aparece.
- **Si se cae Kafka o Schema Registry**, se sigue cobrando y los eventos esperan en la Outbox.
- Pueden correr varias réplicas a la vez: cada una toma filas distintas de la Outbox.

| Carpeta | Contenido |
|---|---|
| `cmd/pagos` | El `main`: lee la configuración y abre los puertos |
| `internal/dominio`, `internal/aplicacion` | Reglas del pago y casos de uso, sin dependencias de red |
| `internal/postgres` | Migraciones, pagos y Outbox |
| `internal/servidor` | gRPC: errores, correlación, salud, límite y pasarela simulada |
| `internal/relay`, `internal/kafka` | Publicación de la Outbox en Avro |
| `internal/trazas` | OpenTelemetry: spans, `traceparent` y `trace_id` en los registros |
| `internal/arranque`, `internal/configuracion`, `internal/metricas` | Ciclo de vida, variables y Prometheus |
| `corte` | Scripts para pasar los pagos del monolito a esta base, con su [procedimiento](corte/README.md) |
| `gen/ticketerav1` | Código generado; se regenera con `go generate ./...` |

## Variables

| Variable | Por defecto | Uso |
|---|---|---|
| `POSTGRES_BASE`, `POSTGRES_USUARIO`, `POSTGRES_CONTRASENA` | obligatorias | Base propia de Pagos |
| `POSTGRES_HOST`, `POSTGRES_PUERTO` | `127.0.0.1`, `5432` | |
| `PAGOS_BD_CONEXIONES` | `10` | Conexiones por réplica |
| `TICKETERA_EVENTOS_SERVIDORES` | `127.0.0.1:9092` | Kafka; varios se separan con comas |
| `TICKETERA_EVENTOS_REGISTRO_URL` | `http://127.0.0.1:8081` | Schema Registry |
| `TICKETERA_EVENTOS_INTERVALO` | `1s` | Pausa del relay cuando no quedan eventos |
| `TICKETERA_EVENTOS_LOTE` | `50` | Eventos por transacción |
| `TICKETERA_EVENTOS_MAXIMO_INTENTOS` | `20` | Intentos antes de abandonar un evento que no cabe en su esquema. Las fallas de Kafka no tienen límite |
| `TICKETERA_EVENTOS_TIEMPO_ENVIO` | `5s` | Espera de la confirmación de Kafka |
| `PAGOS_MODO` | `APROBAR` | `APROBAR`, `RECHAZAR`, `RECHAZAR_FONDOS` o `APROBAR_TARDE` |
| `PAGOS_RETRASO_TARDIO` | `10m30s` | Cuándo se aprueba un pago del modo tardío |
| `PAGOS_INTERVALO_TARDIOS` | `5s` | Cada cuánto se revisan los pagos tardíos |
| `PAGOS_LATENCIA`, `PAGOS_FALLAS_PORCENTAJE` | `0s`, `0` | Pasarela lenta o con fallas, para probar plazos y circuit breaker |
| `PAGOS_MAX_CONCURRENCIA` | `64` | Llamadas a la vez por réplica; las demás reciben `RESOURCE_EXHAUSTED` |
| `PAGOS_PUERTO_GRPC`, `PAGOS_PUERTO_METRICAS` | `9090`, `8081` | |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | vacía | Collector, por OTLP/gRPC (`http://<servicio>:4317`). Vacía, no se exporta nada, pero los registros llevan `trace_id` igual |
| `OTEL_SERVICE_NAME`, `OTEL_TRACES_SAMPLER`, `OTEL_TRACES_SAMPLER_ARG` | `pagos`, las del SDK | Variables estándar de OpenTelemetry |

Las duraciones usan el formato de Go (`500ms`, `5s`, `10m30s`). Con un valor inválido el servicio no arranca y dice qué variables corregir.

## Ejecutarlo en local

Con las dependencias del compose. Desde `fase2`, con el `.env` ya creado a partir de `.env.example`:

```bash
docker compose -p pagos_local up -d postgres kafka-topicos esquemas-avro
docker compose -p pagos_local exec postgres sh -c 'psql -U $POSTGRES_USER -d $POSTGRES_DB \
  -c "CREATE ROLE pagos LOGIN PASSWORD '"'pagos-local'"'" -c "CREATE DATABASE pagos OWNER pagos"'

cd servicios/pagos
POSTGRES_PUERTO=15432 POSTGRES_BASE=pagos POSTGRES_USUARIO=pagos POSTGRES_CONTRASENA=pagos-local \
TICKETERA_EVENTOS_SERVIDORES=127.0.0.1:19092 TICKETERA_EVENTOS_REGISTRO_URL=http://127.0.0.1:18081 \
go run ./cmd/pagos
```

`-p pagos_local` evita reutilizar los contenedores de la Fase 1, porque el compose trae fijo el nombre `ticketera_fase1`. Si esos contenedores están corriendo, cambia los puertos en el `.env`.

Los ejemplos con `grpcurl` están en la sección 12 del contrato.

## Trazas (Fase 3)

Reutiliza la instrumentación de la Práctica 6. Cada llamada gRPC abre un span y continúa el `traceparent` que reciba. El evento se publica después, desde el relay y tal vez en otra réplica, así que el contexto se guarda con él en `pagos.outbox_trazas` y el mensaje de Kafka sale con su propio `traceparent` de la misma traza. La fila se borra al publicar.

Va en una tabla aparte para no cambiar `pagos.outbox`: el corte y su vuelta atrás copian esa tabla entre Pagos y el monolito, y las columnas tienen que ser iguales. Para volver a una versión anterior de Pagos no hay que tocar la base: la versión vieja no usa la tabla nueva.

Un Collector caído no afecta los cobros: se pierden trazas y queda un aviso en el registro.

## Imagen

```bash
docker build -f servicios/pagos/Dockerfile -t ticketera-pagos:local .   # desde fase2
```

Es un binario estático sobre distroless, sin shell y con el usuario 65532. Corre con la raíz de solo lectura y sin privilegios.

## Pruebas

```bash
go test -race ./...    # con Docker: PostgreSQL, Kafka y Schema Registry reales
go test -short ./...   # sin Docker
```

- `PAGOS_BD_PRUEBA=<url>` hace que las pruebas de PostgreSQL usen esa base, para un agente de Jenkins sin Docker. En ese caso se omiten la prueba de punta a punta y la del corte.
- La prueba de punta a punta (`internal/arranque`) crea la base, los tópicos y los esquemas con los scripts de `infra/`, corta la red con la base y con Kafka, y lee los mensajes con el consumidor de Confluent en Java.

## Si algo falla

| Síntoma | Causa probable | Qué revisar |
|---|---|---|
| El pod no llega a Ready y el registro dice "todavía no se puede migrar" | No llega a PostgreSQL o la contraseña no es correcta | `causa` en esa línea; el Secret `pagos-bd` y `POSTGRES_HOST` |
| `ENVIO_FALLIDO` repetido y `ticketera_outbox_pendientes` sube | Kafka o Schema Registry no responden, o falta el tópico o el esquema | `causa` en esa línea. Los eventos salen solos al corregirlo |
| `ABANDONADO` | El contenido no cabe en el esquema registrado | `ultimo_error` en `pagos.outbox`. Después de corregirlo, `UPDATE pagos.outbox SET intentos = 0 WHERE id = '<eventId>'` |
| `RESOURCE_EXHAUSTED` | La réplica llegó a `PAGOS_MAX_CONCURRENCIA` | Réplicas del HPA y `grpc_server_handling_seconds` |
| `UNAVAILABLE` con razón `FALLA_SIMULADA` | `PAGOS_FALLAS_PORCENTAJE` es mayor que 0 | Los valores del chart |
