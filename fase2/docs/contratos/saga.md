# Saga de compra con Inventario y Pagos por red (Fase 2)

- **Estado:** borrador. Describe el diseño; en el código, las llamadas a Inventario y a Pagos siguen siendo en proceso.
- **Base:** la Saga orquestada del [ADR-003](../adr/ADR-003-saga-orquestada.md).
- **Relacionados:** [inventario.md](inventario.md) y [pagos.md](pagos.md).

## 1. Qué cambia y qué no

Órdenes sigue siendo el orquestador, con los mismos nueve estados, las mismas transiciones y la tabla `saga_pasos`. Lo que cambia es que `obtenerVigente`, `confirmar`, `liberar`, `cobrar` y `revertir` pasan por la red: pueden tardar, fallar o quedar sin respuesta aunque se hayan aplicado.

La columna nueva y los límites que todavía no se midieron van marcados como **propuesta**. Los plazos, reintentos y umbrales están en la sección 13 de [inventario.md](inventario.md) y la 6 de [pagos.md](pagos.md), y hay que medirlos.

## 2. Estados

| Estado interno | Valor público (`ordenes.proto`) | Significa |
|---|---|---|
| `PENDIENTE_PAGO` | `ESTADO_ORDEN_PENDIENTE_PAGO` | orden creada, sin resultado del cobro |
| `PAGO_APROBADO` | `ESTADO_ORDEN_EN_PROCESO` | llegó el pago; falta confirmar el asiento |
| `CONFIRMANDO_ASIENTO` | `ESTADO_ORDEN_EN_PROCESO` | se está vendiendo el asiento |
| `PENDIENTE_BOLETO` | `ESTADO_ORDEN_EN_PROCESO` | asiento vendido; falta el boleto |
| `COMPENSANDO` | `ESTADO_ORDEN_EN_PROCESO` | se está revirtiendo el pago |
| `COMPLETADA` | `ESTADO_ORDEN_COMPLETADA` | asiento vendido y boleto emitido |
| `RECHAZADA` | `ESTADO_ORDEN_RECHAZADA` | la pasarela rechazó el cobro |
| `EXPIRADA` | `ESTADO_ORDEN_EXPIRADA` | la reserva venció sin pago |
| `COMPENSADA` | `ESTADO_ORDEN_COMPENSADA` | hubo pago y se revirtió |

`EXPIRADA` cuenta como final, pero un pago tardío la mueve a `COMPENSANDO`. Un comprador que vio `EXPIRADA` puede ver después `EN_PROCESO` y luego `COMPENSADA`.

## 3. Transiciones

La creación de la orden deja `PENDIENTE_PAGO` y no escribe en `saga_pasos`. Cada cambio posterior escribe un renglón en la misma sentencia.

| Desde | Hacia | `motivo` | Qué lo provoca |
|---|---|---|---|
| `PENDIENTE_PAGO` | `PAGO_APROBADO` | `PAGO_APROBADO` | evento `PagoAprobado` |
| `PENDIENTE_PAGO` | `RECHAZADA` | `PAGO_RECHAZADO:<motivo>` | evento `PagoRechazado` |
| `PENDIENTE_PAGO` | `EXPIRADA` | `RESERVA_EXPIRADA` | evento `ReservaExpirada` |
| `PAGO_APROBADO` | `CONFIRMANDO_ASIENTO` | `CONFIRMAR_ASIENTO` | el orquestador |
| `CONFIRMANDO_ASIENTO` | `PENDIENTE_BOLETO` | `ASIENTO_VENDIDO` | `ConfirmarReserva` responde `CONFIRMADA` |
| `CONFIRMANDO_ASIENTO` | `COMPENSANDO` | `RESERVA_NO_VIGENTE` | `ConfirmarReserva` responde `NO_VIGENTE` |
| `PENDIENTE_BOLETO` | `COMPLETADA` | `BOLETO_EMITIDO` | respuesta de Notificaciones |
| `EXPIRADA` | `COMPENSANDO` | `PAGO_TARDIO` | evento `PagoAprobado` sobre una orden expirada |
| `COMPENSANDO` | `COMPENSADA` | `PAGO_REVERTIDO` | `RevertirPago` y `LiberarReserva` terminaron |

## 4. Guardar, confirmar el offset y recién llamar

Hoy el consumidor llama a Inventario dentro del manejo del mensaje, así que una falla hace releer el mismo evento y detiene la partición. Con la llamada por red el orden pasa a ser:

1. **Guardar** el cambio de estado en PostgreSQL.
2. **Confirmar el offset** en Kafka.
3. **Llamar** a Inventario.

Si la llamada falla, el evento ya no se vuelve a leer: la orden quedó en un estado intermedio y `retomarDetenidas` la recoge (corre cada 15 s y toma las que llevan 30 s sin cambios, así que la demora es de 30 a 45 s). Las llamadas no deben retener al consumidor más allá de sus plazos.

Si el monolito cae entre el paso 1 y el 2, el evento llega de nuevo y no hace nada, porque el cambio de estado está condicionado al estado anterior.

## 5. Pago rechazado: la liberación pendiente

`RECHAZADA` es un estado final, así que si la liberación fallara después de guardar, nadie la volvería a intentar.

**Propuesta:** una columna `ordenes.ordenes.liberacion_pendiente boolean NOT NULL DEFAULT false`.

1. La misma sentencia que pasa la orden a `RECHAZADA` enciende `liberacion_pendiente`.
2. Después de confirmar el offset se llama a `LiberarReserva`.
3. Con `LIBERADA` o `YA_LIBRE` se apaga la bandera. `LiberarReserva` es idempotente, así que repetirla no hace daño.
4. `retomarDetenidas` revisa, además de los estados intermedios, las órdenes `RECHAZADA` con la bandera encendida.

Si Inventario responde `NOT_FOUND` o `TRANSICION_INVALIDA`, reintentar no lo arregla: se registra el error, se suma a un contador y se apaga `liberacion_pendiente`, para no reintentar para siempre.

Entre el paso 1 y el 3 la orden ya se ve `RECHAZADA` y el asiento todavía `RESERVADO`. Si Inventario está caído y la reserva vence antes, la expiración libera el asiento y la llamada posterior responde `YA_LIBRE`.

## 6. Llamadas a Inventario

| Operación | Si no hay respuesta |
|---|---|
| `ObtenerReservaVigente` (en `CrearOrden`) | no se crea la orden |
| `ConfirmarReserva` | se repite con la misma `orden_id`; si ya se había aplicado responde `CONFIRMADA` |
| `LiberarReserva` | se repite; si ya se había aplicado responde `YA_LIBRE` |

**`CrearOrden` sin Inventario.** Responde `UNAVAILABLE` (razón `INVENTARIO_NO_DISPONIBLE`, propuesta) en lugar del `INTERNAL` que saldría hoy. El comprador puede reintentar con la misma `reserva_id`: hay una sola orden por reserva. Si la orden ya existía, se devuelve sin llamar a Inventario.

**Circuit breaker de Inventario abierto:**

- `retomarDetenidas` deja para después las órdenes que necesitan Inventario y sigue con las de `PENDIENTE_BOLETO`. Sin esto, las que fallan ocuparían el lote de 50, que se ordena por la última actualización.
- El consumidor sigue leyendo y guardando estados. No llama a Inventario mientras el circuito está abierto.
- Cuando el circuito pasa a semiabierto, `retomarDetenidas` hace las llamadas de prueba.

Las llamadas a Inventario tienen su propio **bulkhead**, separado del de Pagos.

### Backpressure del consumidor

El consumidor limita lo que toma para no acumular trabajo en memoria:

- **Mensajes por lectura:** un máximo por `poll` (hoy son 50).
- **Procesamiento:** una cantidad acotada de mensajes a la vez. El offset de cada partición se confirma solo hasta donde todos los anteriores ya guardaron su estado.
- **Cola local llena:** solo en ese caso se pausan **los tres tópicos juntos**, sin dejar de hacer `poll`, y se reanudan cuando la cola baja. Después de un rebalanceo hay que volver a aplicar la pausa.

Los límites son propuestas que hay que medir.

**Por qué no se pausa al abrirse el circuito.** Se pensó en pausar `pago-aprobado` y `pago-rechazado` cuando Inventario no responde, y se descartó. El estado ya se guarda antes de llamar, así que el consumidor no falla ni se traba por una caída de Inventario. Además, con solo esos dos tópicos en pausa, `reserva-expirada` podría atenderse primero y un pago hecho a tiempo se trataría como tardío.

## 7. Llamadas a Pagos

### Timeout: consultar antes de reintentar o compensar

Un `DEADLINE_EXCEEDED` o un `UNAVAILABLE` no dicen si el cobro ocurrió. Nunca se pasa a `RECHAZADA` por un timeout y no hace falta un estado nuevo: la orden se queda donde estaba.

Después de un `CobrarOrden` sin respuesta se llama a `ConsultarPago(orden_id)`:

| `ConsultarPago` | Qué hace el orquestador |
|---|---|
| Devuelve el pago | marca `cobro_solicitado_en`; el resultado llega por `PagoAprobado` o `PagoRechazado` |
| `NOT_FOUND PAGO_NO_ENCONTRADO` | reintenta `CobrarOrden` con la misma `orden_id` |
| Tampoco responde | no hace nada más; lo intenta en la próxima pasada |

Reintentar es seguro aunque la primera llamada todavía esté en camino, porque Pagos guarda un solo cobro por `orden_id`. Después de un reinicio, Órdenes no recuerda si ya había llamado y vuelve a llamar a `CobrarOrden`, que devuelve el pago existente.

Con `RevertirPago` sin respuesta se consulta igual: si el pago ya está `REVERTIDO` se sigue con la liberación, y si está `APROBADO` se vuelve a revertir.

Para esto el puerto `CobrosDePagos` necesita una operación de consulta, además de `cobrar` y `revertir`.

`FAILED_PRECONDITION COBRO_DISTINTO` es un error del llamador: no se reintenta, se registra y la orden espera a que venza la reserva.

### Circuit breaker de Pagos abierto

- `pedirCobros` **no llama**. La orden queda en `PENDIENTE_PAGO`; si Pagos vuelve antes de que venza la reserva se cobra en una pasada siguiente, y si no, pasa a `EXPIRADA` con `ReservaExpirada`.
- Las órdenes en `COMPENSANDO` esperan en ese estado y `retomarDetenidas` las vuelve a intentar. Ningún reembolso se pierde.
- Las reservas, las consultas y `CrearOrden` siguen funcionando.
- `pedirCobros` no cobra una orden cuya `reserva_expira_en` ya pasó, para no cobrar algo que habría que revertir si `ReservaExpirada` se atrasa.

### Bulkhead de Pagos

`CobrarOrden`, `ConsultarPago` y `RevertirPago` comparten un límite de llamadas simultáneas por réplica (la propuesta de partida es 10), aparte del de Inventario. Estas llamadas no corren en los hilos que atienden gRPC, así que un Pagos lento no deja sin atención a las compras ni a las consultas.

## 8. Pago tardío y expiración concurrente

La reserva dura 10 minutos y la expiración la decide Inventario.

- **Confirmar y expirar a la vez:** los dos son `UPDATE` condicionados sobre la misma reserva y solo uno cambia la fila. Si gana la confirmación, la expiración no hace nada. Si gana la expiración, `ConfirmarReserva` responde `NO_VIGENTE` y se compensa.
- **`ReservaExpirada` antes que el pago:** la orden pasa a `EXPIRADA`, y el `PagoAprobado` que llegue después la lleva a `COMPENSANDO`.
- **Pago antes que `ReservaExpirada`:** la confirmación encuentra la reserva vencida y se compensa. El evento de expiración que llegue después no cambia nada.
- **Inventario caído:** si no vuelve antes de que venza la reserva, un pago ya aprobado termina revertido. El asiento nunca se vende a dos compradores.

## 9. Reinicio y recuperación

El estado de la Saga vive en PostgreSQL. Al volver a arrancar:

| Qué quedó pendiente | Quién lo retoma |
|---|---|
| Orden sin cobro pedido | `pedirCobros` |
| Orden en un estado intermedio | `retomarDetenidas` |
| Orden `RECHAZADA` con `liberacion_pendiente` | `retomarDetenidas` |
| Evento sin offset confirmado | el consumidor, que lo vuelve a leer |

El circuit breaker vive en memoria y arranca cerrado. Los eventos repetidos se descartan por `eventId` con Redis; si Redis no está, el cambio condicionado en PostgreSQL evita que se apliquen dos veces ([ADR-005](../adr/ADR-005-idempotencia-de-consumidores.md)).

## 10. El boleto va después de confirmar el asiento

A `PENDIENTE_BOLETO` solo se llega cuando `ConfirmarReserva` respondió `CONFIRMADA`, y solo desde ahí se pide el boleto. Una respuesta perdida o un error no alcanzan para emitirlo.

## 11. Correlación

- La orden guarda el `x-correlation-id` de `CrearOrden`, y los procesos periódicos lo vuelven a abrir.
- El consumidor lo toma del header del mensaje.
- Hace falta un interceptor de **cliente** gRPC que lo envíe a Inventario y a Pagos; hoy no existe ningún cliente gRPC en el monolito.
- `ReservaExpirada` nace de un proceso sin petición, así que lleva un id nuevo, y el renglón de `saga_pasos` que provoca no comparte el id de la compra.

## 12. Pruebas esperadas

En [fixtures/saga/](fixtures/saga/) hay datos de ejemplo del flujo feliz, el rechazo, los dos timeouts, el pago tardío y el evento duplicado. El reinicio, Inventario caído y el circuito de Pagos abierto no tienen fixture: se prueban deteniendo procesos.

| Caso | Resultado esperado |
|---|---|
| Flujo feliz | `COMPLETADA`, asiento `VENDIDO`, un boleto |
| Pago rechazado | `RECHAZADA`, `liberacion_pendiente` apagada, asiento `DISPONIBLE` |
| Timeout **antes** del cobro | la consulta no encuentra pago, se reintenta y hay un solo cobro |
| Timeout **después** del cobro | la consulta encuentra el pago, no se cobra otra vez y la compra se completa |
| Reserva expirada y pago tardío | `COMPENSADA`, sin boleto, asiento sin vender |
| Evento duplicado | un solo renglón por transición y un solo boleto |
| Reinicio a mitad de la compra | la orden termina sola, como en `pruebas/saga/reinicio_a_mitad.py` |
| Inventario caído al confirmar | la orden queda en `CONFIRMANDO_ASIENTO` y se completa al volver, o se compensa si venció |
| Pagos con el circuito abierto | `PENDIENTE_PAGO` hasta que Pagos vuelva o la reserva venza |

En el rechazo, la prueba tiene que esperar a que el asiento quede libre y no suponer que ya lo está al ver `RECHAZADA`.

## 13. Por confirmar

- La columna `liberacion_pendiente`.
- Qué biblioteca se usa para el circuit breaker y el bulkhead.
- Los plazos, reintentos, umbrales y límites de los dos circuit breakers y bulkheads.
- El máximo de mensajes por lectura, la concurrencia y el tamaño de la cola del consumidor.
