# Contrato de Pagos (Fase 2)

- **Estado:** borrador para el acuerdo H0 del 15/12. Lo cierran Aplicación (orquestador) y Operación (Pagos); Plataforma confirma puertos, nombres y Secrets.
- **Archivos:** `fase2/proto/pagos.proto` y este documento.
- **Base:** el módulo Pagos de la Fase 1 en `v1.0.0` (`c298f91`).

## 1. Qué cambia y qué no

En la Fase 1, Órdenes llama a Pagos dentro del mismo proceso, mediante el puerto `CobrosDePagos` (`cobrar` y `revertir`). El resultado del cobro le llega a la Saga como evento `PagoAprobado` o `PagoRechazado`. En la Fase 2, Pagos pasa a ser un servicio en Go con su propia base de datos.

| Tema | Fase 1 | Fase 2 |
|---|---|---|
| Llamada de Órdenes a Pagos | `CobrarOrden.ejecutar` y `RevertirPago.ejecutar` en el mismo proceso | gRPC `PagosService.CobrarOrden` y `RevertirPago`, con plazo, reintentos y circuit breaker del lado del monolito |
| Resultado del cobro para la Saga | Eventos `PagoAprobado` y `PagoRechazado` | **Sin cambio:** los mismos eventos, tópicos y esquemas Avro |
| Idempotencia | `UNIQUE (orden_id)` en `pagos.pagos` | **Sin cambio:** la misma restricción en la base de Pagos |
| Datos | Esquema `pagos` en la base del monolito | Base propia de Pagos con las mismas tablas y los mismos ids |
| Consulta del pago | No existía | `ConsultarPago`, para reconciliar después de un timeout |
| Pasarela simulada | `TICKETERA_PAGOS_MODO` | `PAGOS_MODO`, con los mismos cuatro modos, más latencia y fallas configurables |

El orquestador sigue avanzando **solo con los eventos**. La respuesta síncrona sirve para registrar y medir, no para mover la orden. Así la Saga tiene un solo camino, el mismo que se probó en la Fase 1 (ADR-003), con reinicios incluidos.

No se usa el evento `PagoProcesado` de la Práctica 3. Los eventos de este flujo son los de `fase1/avro`.

## 2. Quién llama y cómo se protege

- Solo el orquestador de Órdenes, desde el monolito. El cliente final nunca llama a Pagos, y `PagosService` no se publica en la fachada ni en el Ingress.
- El Service de Kubernetes es `ClusterIP`. Propuesta: una NetworkPolicy que solo admita tráfico hacia el puerto 9090 de Pagos desde los pods del monolito. Para que se aplique, el CNI tiene que soportarlas (Calico sí, Flannel no). La decisión es D3.
- La metadata `x-correlation-id` funciona igual que en la Fase 1: se acepta si cumple `[A-Za-z0-9_:-]{1,64}`, y si no se genera una nueva. Vuelve en la respuesta, se guarda en la Outbox y viaja en el header de Kafka del mismo nombre.
- `authorization` depende de D3. Con NetworkPolicy sola no se exige. Con JWT entre servicios, el monolito obtiene un token por *client credentials* de Keycloak y Pagos valida firma, emisor y rol.

## 3. Métodos

| Método | Qué hace | Idempotente | Se puede reintentar |
|---|---|---|---|
| `CobrarOrden` | Crea el único pago de la orden según el modo de la pasarela. Si la orden ya tiene pago, lo devuelve con `creado = false`, sin cobrar ni registrar otro evento | Sí, por `orden_id` | Sí, aunque la llamada anterior haya terminado en timeout |
| `ConsultarPago` | Devuelve el pago de la orden, o `NOT_FOUND` si no tiene | Sí (lectura) | Sí |
| `RevertirPago` | Compensa un pago `APROBADO` y lo deja `REVERTIDO`. Si ya estaba revertido responde `REVERTIDO`; si no hay pago aprobado responde `SIN_PAGO_APROBADO` y devuelve el pago tal como está | Sí | Sí |

Reglas de `CobrarOrden`:

- Todos los campos son obligatorios: `orden_id` y `reserva_id` son UUID, `monto.moneda` es un código ISO 4217 de tres letras y `monto.centavos` es mayor o igual a cero.
- Si la orden ya tiene pago pero llega con otra `reserva_id` u otro monto, responde `FAILED_PRECONDITION` con razón `COBRO_DISTINTO`. Una misma clave con datos distintos es un error del llamador, no un reintento.
- El pago y su evento se guardan en la misma transacción (Outbox). Un `PagoAprobado` o `PagoRechazado` se publica una vez por pago, aunque `CobrarOrden` se llame varias veces.
- En el modo `APROBAR_TARDE` el pago queda `PENDIENTE` y no se registra ningún evento. Una tarea lo aprueba al vencer el retraso y entonces registra el `PagoAprobado`.

## 4. Errores

Los errores siguen la convención de la Fase 1: `google.rpc.Status` con un detalle `ErrorInfo` de dominio `ticketera.v1` y una razón estable.

| Código gRPC | Razón | Cuándo | ¿Reintentar? | ¿Cuenta como falla para el circuit breaker? |
|---|---|---|---|---|
| `INVALID_ARGUMENT` | `ARGUMENTO_INVALIDO` | Falta un campo o un UUID no es válido | No | No |
| `NOT_FOUND` | `PAGO_NO_ENCONTRADO` | `ConsultarPago` de una orden sin pago | No | No |
| `FAILED_PRECONDITION` | `COBRO_DISTINTO` | La orden ya tiene un pago con otros datos | No | No |
| `UNAUTHENTICATED` / `PERMISSION_DENIED` | `TOKEN_INVALIDO` / `PERMISO_DENEGADO` | Solo si D3 elige JWT | No | No |
| `RESOURCE_EXHAUSTED` | `PAGOS_SATURADO` | El servicio llegó a su límite de llamadas simultáneas y rechazó la llamada antes de tocar la base | Sí, con backoff | Sí |
| `UNAVAILABLE` | `FALLA_SIMULADA` o `BASE_NO_DISPONIBLE` | Falla inyectada (antes de tocar la base) o base caída | Sí | Sí |
| `DEADLINE_EXCEEDED` | (lo pone gRPC) | Venció el plazo del llamador. **El cobro pudo haber ocurrido** | Sí, porque `CobrarOrden` es idempotente | Sí |
| `INTERNAL` | `ERROR_INTERNO` | Falla inesperada, sin detalles | Sí, como máximo una vez | Sí |

Los errores de negocio (`INVALID_ARGUMENT`, `NOT_FOUND`, `FAILED_PRECONDITION`) son respuestas correctas del servicio. No deben abrir el circuito.

## 5. Timeout no es rechazo: reconciliación

Un `DEADLINE_EXCEEDED` o un `UNAVAILABLE` no dicen si el cobro ocurrió. El orquestador nunca mueve la orden a `RECHAZADA` por un timeout.

1. La tarea que pide cobros (cada 1 s en la Fase 1) solo marca `cobro_solicitado_en` cuando `CobrarOrden` responde bien. Si falla o el circuito está abierto, la orden sigue en `PENDIENTE_PAGO` y la próxima pasada vuelve a llamar con el mismo `orden_id`.
2. Como el pago es único por orden, la llamada repetida devuelve el pago que ya existía (`creado = false`) y no cobra dos veces.
3. Si la reserva vence mientras tanto, la orden pasa a `EXPIRADA`. Si después llega un `PagoAprobado` de un cobro que sí ocurrió, la Saga de la Fase 1 ya lo compensa: `EXPIRADA → COMPENSANDO → RevertirPago → COMPENSADA`. El asiento nunca se reasigna.
4. `ConsultarPago` sirve para diagnosticar una orden detenida y para que el orquestador confirme el estado antes de compensar, si Aplicación lo decide en T04.

La pérdida de Redis no puede causar un segundo cobro: la barrera es la restricción `UNIQUE (orden_id)` de la base de Pagos, no Redis. Pagos no consume Kafka, así que tampoco usa Redis.

## 6. Plazos, reintentos y circuit breaker (propuesta para T05)

Del lado del monolito, a medir y ajustar con la prueba de carga (T13):

| Parámetro | Valor inicial | Por qué |
|---|---|---|
| Plazo de `CobrarOrden` y `RevertirPago` | 2 s | Pagos hace un INSERT y un INSERT de Outbox (milisegundos); 2 s deja margen para una pausa de GC o una base con carga |
| Plazo de `ConsultarPago` | 1 s | Lectura por clave única |
| Reintentos | 3 intentos en total; backoff exponencial de 100 ms con factor 2, *full jitter* y tope de 1 s | Solo los códigos marcados como reintentables en §4 |
| Circuit breaker | Ventana de 20 llamadas; se abre con 50 % de fallas o 50 % de llamadas lentas (más de 1 s); queda abierto 10 s y prueba con 3 llamadas | Con el circuito abierto la orden se queda en `PENDIENTE_PAGO` (estado pendiente) y la tarea lo reintenta después |
| Bulkhead | Como máximo 10 llamadas simultáneas a Pagos por réplica del monolito | Si Pagos se vuelve lento, el resto del monolito sigue atendiendo reservas y consultas |

Del lado del servicio: hasta 64 llamadas simultáneas por réplica y un pool de 10 conexiones a PostgreSQL. Lo que exceda se rechaza con `RESOURCE_EXHAUSTED` (backpressure en la entrada).

## 7. Eventos (sin cambio de contrato)

| Evento | Tópico | Clave | Esquema |
|---|---|---|---|
| `PagoAprobado` | `pago-aprobado` | `reservaId` | `fase1/avro/PagoAprobado.avsc` |
| `PagoRechazado` | `pago-rechazado` | `reservaId` | `fase1/avro/PagoRechazado.avsc` |

- Mismo formato que el relay de la Fase 1: valor Avro con el formato de Confluent (byte mágico, id del esquema y datos), subject `<tópico>-value` (`TopicNameStrategy`) y la última versión registrada. El servicio no registra esquemas.
- Headers `x-correlation-id` y `eventId`. El `eventId` es el id de la fila de la Outbox y no cambia entre reintentos.
- Productor con `acks=all` y modo idempotente.
- Con dos o más réplicas, cada una publica su Outbox con `SELECT … FOR UPDATE SKIP LOCKED`. Así dos réplicas no toman la misma fila. Si un mensaje se repite igual, los consumidores lo descartan por `eventId` (ADR-005).

## 8. Datos

- Base propia `pagos` con las tablas `pagos.pagos` y `pagos.outbox`, con las mismas columnas que la migración `V1__esquema_pagos.sql` de la Fase 1. Así la migración copia filas sin transformarlas y conserva los ids.
- Si es una instancia PostgreSQL propia o una base aparte dentro de una instancia compartida, con usuario y contraseña exclusivos, depende de INC-04 y de Plataforma (T19).
- Las migraciones se aplican al arrancar, con un candado de PostgreSQL (*advisory lock*) para que dos réplicas no migren a la vez.
- La copia de los datos y el corte con un solo escritor están en [`servicios/pagos/corte`](../../servicios/pagos/corte/README.md). La venta sigue durante el corte: los cobros esperan unos segundos y la Saga los vuelve a pedir.

## 9. Pasarela simulada y fallas

| Variable | Valores | Por defecto | Uso |
|---|---|---|---|
| `PAGOS_MODO` | `APROBAR`, `RECHAZAR`, `RECHAZAR_FONDOS`, `APROBAR_TARDE` | `APROBAR` | Los mismos modos de la Fase 1 |
| `PAGOS_RETRASO_TARDIO` | duración, por ejemplo `10m30s` | `10m30s` | Cuándo se aprueba un pago del modo tardío (más que los 10 minutos de la reserva) |
| `PAGOS_LATENCIA` | duración | `0s` | Espera antes de procesar `CobrarOrden` y `RevertirPago`, para probar plazos y el circuit breaker. Si el plazo del llamador vence durante la espera, el cobro no se hace |
| `PAGOS_FALLAS_PORCENTAJE` | 0 a 100 | `0` | Porcentaje de llamadas a `CobrarOrden` y `RevertirPago` que fallan con `UNAVAILABLE`/`FALLA_SIMULADA` antes de tocar la base. `ConsultarPago` nunca falla a propósito, porque es la vía para reconciliar |
| `PAGOS_MAX_CONCURRENCIA` | entero | `64` | Llamadas simultáneas por réplica antes de responder `RESOURCE_EXHAUSTED` |

El resto de las variables está en el [README del servicio](../../servicios/pagos/README.md).

En el clúster se cambian con `helm upgrade --set` o editando el ConfigMap y reiniciando el Deployment.

## 10. Despliegue

| Tema | Propuesta (la confirma Plataforma en `acuerdos-infra.md`) |
|---|---|
| Puertos | gRPC 9090; métricas HTTP 8081 en `/metrics` |
| Salud | `grpc.health.v1.Health`: el servicio `""` responde mientras el proceso vive, y `ticketera.v1.PagosService` solo cuando la base responde |
| Probes | *startup* y *liveness* con `grpc: {port: 9090}` (servicio `""`); *readiness* con `grpc: {port: 9090, service: ticketera.v1.PagosService}`. Si se cae la base, el pod sale de los endpoints pero no se reinicia |
| Imagen | Binario estático en `gcr.io/distroless/static-debian12:nonroot` (usuario 65532), con tag igual al SHA del commit |
| Recursos | requests 50m CPU y 64Mi; limits 500m y 128Mi. Medido en local con una réplica y esos límites: a 100 cobros por segundo, p95 de 3 ms y unos 80m de CPU; saturada, unos 1400 por segundo. La memoria no pasó de 20 MiB |
| Conexiones gRPC | El servidor pide renovarlas cada 30 s, sin cortar llamadas. Así un cliente con `round_robin` sobre `pagos-pods` vuelve a consultar el DNS y descubre las réplicas nuevas del HPA |
| Actualizaciones | Un pod nuevo lleva 30 s listo antes de retirar uno viejo (`segundosListo`). Sin esa espera, las dos réplicas cambiaban en 12 s y un cliente con `round_robin` fallaba unos 5 s, hasta volver a consultar el DNS. Con ella, un despliegue y un rollback con Helm a 100 cobros por segundo terminaron sin fallas |
| Kafka caído | No afecta a la *readiness*: se sigue cobrando y los eventos esperan en la Outbox |
| Réplicas | 2, con PodDisruptionBudget `minAvailable: 1` y antiafinidad preferida por nodo |

## 11. Métricas

Propuesta de convención común (para `acuerdos-infra.md`):

- **RED de gRPC, mismo nombre en Java y en Go:**
  - `grpc_server_handled_total{grpc_service, grpc_method, grpc_code}` es un contador.
  - `grpc_server_handling_seconds_bucket{grpc_service, grpc_method, le}` es un histograma.
  - Son los nombres de `go-grpc-middleware/providers/prometheus`. En Java se registran con Micrometer desde un interceptor (`grpc.server.handled` y `grpc.server.handling`).
  - `grpc_code` lleva el nombre del código como en Go: `OK`, `NotFound`, `FailedPrecondition`, `ResourceExhausted`, `DeadlineExceeded`. Java tiene que convertir `NOT_FOUND` a `NotFound`; si no, el mismo error queda en dos series distintas. En los registros es al revés: los dos servicios escriben `NOT_FOUND`, como en la Fase 1.
  - Las series empiezan en cero al arrancar. Así `rate()` también cuenta la primera llamada.
- **Buckets en segundos:** 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5 y 10. Tienen que ser iguales en los dos lenguajes para poder sumar los histogramas.
- **Métricas de negocio con prefijo `ticketera_`.** Etiquetas permitidas: `servicio`, `resultado`, `topico` y `evento_id`. **Nunca** `orden_id`, `reserva_id`, `asiento_id` ni el comprador, porque cada valor distinto crea una serie nueva.
- **Gauges replicados:** se agregan con `max`, no con `sum`. Si dos réplicas leen el mismo conteo de la base, sumarlas lo duplica.

Métricas propias de Pagos. La etiqueta `servicio` la agrega Prometheus desde el chart, no el código:

| Métrica | Tipo | Etiquetas |
|---|---|---|
| `ticketera_pagos_cobros_total` | contador | `resultado` = `aprobado`, `rechazado` o `pendiente` (solo cuando `creado = true`) |
| `ticketera_pagos_reversiones_total` | contador | `resultado` = `revertido` (solo cuando la llamada cambió el pago, no al repetirla) o `sin_pago_aprobado` |
| `ticketera_pagos_aprobados_tarde_total` | contador | — |
| `ticketera_outbox_pendientes` | gauge | — (la lee cada réplica de la misma tabla: se agrega con `max`) |
| `ticketera_outbox_publicados_total` | contador | `topico` |
| `ticketera_pagos_fallas_simuladas_total` | contador | — |

## 12. Fixtures para probar el contrato

Desde un pod del clúster o con `kubectl port-forward svc/pagos 9090:9090`. El `.proto` se pasa con `-import-path fase2/proto -proto pagos.proto`.

```bash
# Éxito (PAGOS_MODO=APROBAR): creado=true, estado APROBADO
grpcurl -plaintext -import-path fase2/proto -proto pagos.proto \
  -H 'x-correlation-id: fixture-cobro-1' \
  -d '{"orden_id":"11111111-1111-4111-8111-111111111111","reserva_id":"22222222-2222-4222-8222-222222222222","monto":{"moneda":"GTQ","centavos":"45000"}}' \
  localhost:9090 ticketera.v1.PagosService/CobrarOrden

# Repetición con los mismos datos: creado=false y el mismo pago_id; no se publica otro evento
# Repetición con otro monto: FAILED_PRECONDITION / COBRO_DISTINTO
# Rechazo (PAGOS_MODO=RECHAZAR o RECHAZAR_FONDOS): estado RECHAZADO y motivo
# Tardío (PAGOS_MODO=APROBAR_TARDE): estado PENDIENTE; PagoAprobado al vencer PAGOS_RETRASO_TARDIO

# Timeout: PAGOS_LATENCIA=3s y plazo de 1 s en el llamador
grpcurl -plaintext -max-time 1 -import-path fase2/proto -proto pagos.proto \
  -d '{"orden_id":"33333333-3333-4333-8333-333333333333","reserva_id":"44444444-4444-4444-8444-444444444444","monto":{"moneda":"GTQ","centavos":"45000"}}' \
  localhost:9090 ticketera.v1.PagosService/CobrarOrden
# El plazo vence durante la espera, antes de cobrar: ConsultarPago de esa orden responde NOT_FOUND

# Reconciliación y compensación
grpcurl -plaintext -import-path fase2/proto -proto pagos.proto \
  -d '{"orden_id":"11111111-1111-4111-8111-111111111111"}' localhost:9090 ticketera.v1.PagosService/ConsultarPago
grpcurl -plaintext -import-path fase2/proto -proto pagos.proto \
  -d '{"orden_id":"11111111-1111-4111-8111-111111111111"}' localhost:9090 ticketera.v1.PagosService/RevertirPago
```

Las pruebas automáticas del servicio cubren los mismos casos con una base real en un contenedor.

## 13. Decisiones abiertas

| Id | Pregunta | Propuesta | Decide |
|---|---|---|---|
| D1 | ¿Dónde vive el código de la Fase 2? | `fase2/`, copiado desde `fase1/` en `v1.0.0`; servicios nuevos en `fase2/servicios/<nombre>/` | Equipo |
| D2 | Lenguajes | Inventario en Java (el mismo código de la Fase 1) y Pagos en Go | Equipo |
| D3 | Protección de `PagosService` | NetworkPolicy con Calico; JWT por *client credentials* solo si sobra tiempo | Plataforma y Aplicación |
| D4 | Cómo cambia el monolito de Pagos en proceso a gRPC | Propiedad `ticketera.pagos.destino` = `en-proceso` o `grpc` en el adaptador de Órdenes. El rollback antes del corte de datos es volver a `en-proceso` | Aplicación (T04) |
| D5 | Reemplazo del ADR-004 | Un ADR nuevo con Inventario y Pagos, que marca el ADR-004 como reemplazado: el enunciado de la Fase 2 recomienda Inventario y Pagos y pide circuit breaker sobre Pagos | Aplicación (T08) |
