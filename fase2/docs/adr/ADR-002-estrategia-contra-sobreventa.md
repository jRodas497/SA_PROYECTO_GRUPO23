# ADR-002: Estrategia contra la sobreventa de asientos

- **Estado:** aceptado (revisado por el equipo el 2026-12-12)
- **Fecha:** 2026-12-08
- **Responsable:** Integrante 2 (Aplicación)
- **Tareas:** T09, T10, T11 y T16

## Contexto

El grupo 23 tiene la variante **estadio con asientos numerados**. La unidad que se vende es un asiento concreto en una ocurrencia de un evento, `(eventoId, asientoId)`, y no un cupo de una zona. Cuando abre la venta, muchos compradores piden el mismo asiento a la vez. La regla del enunciado es que dos compradores nunca obtengan el mismo asiento, y la prueba oficial lanza **200 solicitudes simultáneas** por un mismo asiento: exactamente una debe tener éxito. Si la prueba vende dos veces, el rubro vale cero.

Además, durante la calificación se vacía Redis, se detiene Kafka y se reinicia el monolito, así que la protección no puede depender de memoria volátil.

## Factores de decisión

1. **Correctitud bajo concurrencia:** cero sobreventa con 200 solicitudes simultáneas.
2. **Durabilidad:** la garantía debe sobrevivir a un Redis vacío o a un reinicio.
3. **Resultado claro para el perdedor:** un conflicto de negocio (`FAILED_PRECONDITION`), no un error técnico ni un reintento obligatorio.
4. **Coherencia con la expiración:** confirmar, liberar y expirar una reserva compiten por el mismo asiento sin pisarse.
5. **Simplicidad:** que se pueda explicar y diagnosticar en vivo con una consulta SQL.

## Alternativas consideradas

| Alternativa | Cómo funciona | A favor | En contra |
|---|---|---|---|
| **A. Actualización condicional atómica** | `UPDATE asientos_evento SET estado = 'RESERVADO', reserva_id = :r WHERE evento_id = :e AND asiento_id = :a AND estado = 'DISPONIBLE'`. Gana quien actualiza 1 fila | una sola sentencia; PostgreSQL serializa a los competidores sobre la fila; el perdedor recibe 0 filas, sin excepción | la regla queda en el `WHERE`, que hay que repetir en cada transición |
| **B. `SELECT ... FOR UPDATE`** | se bloquea la fila, se revisa el estado en Java y luego se actualiza | la regla se lee en el código de la aplicación | un viaje más a la base de datos; la transacción retiene el bloqueo más tiempo |
| **C. Bloqueo optimista con `version`** | `UPDATE ... WHERE version = :leida`; si otro cambió la fila, 0 filas | sin bloqueos largos | con 200 a la vez, casi todos fallan por versión y no por "ocupado": hay que releer para distinguir el motivo |
| **D. Lock distribuido en Redis** | `SET lock:asiento NX PX ...` antes de reservar | rápido; útil entre varias instancias | volátil: si Redis se vacía en plena ráfaga, desaparece la protección; agrega un punto de falla |

## Decisión

Usar la **alternativa A** (actualización condicional atómica) como primera barrera, más **restricciones durables en PostgreSQL** como segunda barrera:

- `PRIMARY KEY (evento_id, asiento_id)` en `inventario.asientos_evento`.
- `CHECK ((estado = 'DISPONIBLE') = (reserva_id IS NULL))`: el asiento apunta a una reserva si y solo si no está disponible.
- Índice único parcial `una_reserva_viva_por_asiento (evento_id, asiento_id) WHERE estado IN ('ACTIVA', 'CONFIRMADA')`: como máximo una reserva viva por asiento.
- `UNIQUE (comprador_id, request_id)`: un reintento del mismo request no crea otra reserva.

La reserva, la marca del asiento y el evento `ReservaCreada` en la Outbox se guardan en **una sola transacción** del esquema `inventario`.

Las demás transiciones siguen la misma idea:

- **Confirmar:** `WHERE estado = 'ACTIVA' AND expires_at > :ahora`.
- **Expirar:** `WHERE estado = 'ACTIVA' AND expires_at <= :ahora`.
- **Liberar el asiento:** `WHERE reserva_id = :reservaId`.

Así, una expiración atrasada nunca libera la reserva más nueva de otro comprador, y un pago tardío no puede vender un asiento cuya reserva ya expiró.

**Redis no participa** en la protección contra la sobreventa. Se usa para la idempotencia de los consumidores (ADR del equipo y T19), siempre respaldado por restricciones en PostgreSQL.

### Por qué funciona

1. En PostgreSQL (aislamiento `READ COMMITTED`), dos `UPDATE` sobre la misma fila se ponen en fila: el segundo espera a que el primero termine su transacción.
2. Cuando el segundo continúa, **vuelve a evaluar el `WHERE`** con la fila ya cambiada. Ve `RESERVADO`, actualiza 0 filas y el caso de uso responde `ASIENTO_NO_DISPONIBLE`.
3. Si un error de código se saltara la condición, el índice único parcial rechazaría la segunda reserva viva al insertarla y revertiría toda su transacción.

## Evidencia

Pruebas automáticas en `nucleo-aplicacion/`, contra un PostgreSQL real levantado con Testcontainers. Son locales, no la prueba oficial por gRPC de T21:

- `ConcurrenciaReservaTest`: 200 hilos liberados a la vez con un `CountDownLatch`, cada uno con su comprador y su `requestId`.
  - Tres corridas el 2026-12-08 con PostgreSQL 17: `{ASIENTO_NO_DISPONIBLE=199, OK=1}` en 110 ms, 129 ms y 191 ms.
  - Tres corridas el 2026-12-09 con PostgreSQL 18.7, la misma imagen que la infraestructura del proyecto: el mismo resultado en 270 ms, 212 ms y 223 ms.

  Después de la ráfaga, la base de datos tiene el asiento RESERVADO apuntando a la reserva ganadora, una sola reserva y un solo `ReservaCreada` en la Outbox.
- 20 reintentos simultáneos del mismo `requestId` devuelven la misma reserva.
- Una confirmación que llega después de la expiración (pago tardío) responde NO_VIGENTE y no vende el asiento.
- Una expiración atrasada no libera la reserva nueva del mismo asiento.

**Experimento de control** (2026-12-08, PostgreSQL 17): se quitó cada barrera por separado y se repitió la prueba de 200.

| Barreras activas | Resultado |
|---|---|
| `WHERE estado = 'DISPONIBLE'` e índice único | 1 OK, 199 rechazadas |
| solo el índice único | 1 OK, 199 rechazadas (pero los reintentos simultáneos del mismo request fallan) |
| solo el `WHERE` | 1 OK, 199 rechazadas |
| ninguna | **200 OK: sobreventa** (la prueba falla) |

Cada barrera alcanza por sí sola contra la ráfaga, y la prueba detecta la sobreventa cuando faltan las dos.

## Consecuencias

- **Positivas:**
  - La garantía vive en PostgreSQL: sobrevive a un Redis vacío, a Kafka detenido y a reinicios.
  - Los perdedores reciben un conflicto de negocio inmediato, sin reintentos.
  - El estado se diagnostica con un `SELECT` sobre `inventario.asientos_evento` y `inventario.reservas`.
- **Negativas:**
  - Todas las solicitudes por un mismo asiento se serializan en esa fila. Para un asiento es lo correcto; la contención por asientos distintos no se ve afectada.
  - La regla queda repartida entre el dominio, que define las transiciones, y el SQL, que las hace atómicas. Las pruebas del dominio y las de PostgreSQL cubren ambos lados.
  - Las conexiones del pool limitan cuántas solicitudes esperan a la vez. Con la ráfaga real por gRPC, un `DEADLINE_EXCEEDED` o `UNAVAILABLE` no es un conflicto de negocio: es un fallo que hay que investigar (pool, timeouts).
- **Para la Fase 2:** si Inventario se extrae a un servicio, la estrategia no cambia, porque no depende de transacciones entre módulos.

## Seguimiento

- La prueba oficial por gRPC (T21), autenticada y con `docker compose`, ya se ejecutó: 200 solicitudes y una sola reserva en [rafaga-20261211T164524Z](../evidencias/concurrencia/rafaga-20261211T164524Z/) y [rafaga-20261212T135026Z](../evidencias/concurrencia/rafaga-20261212T135026Z/).
