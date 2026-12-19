# Saga de compra con Inventario y Pagos por red (Fase 2)

- **Estado:** en parte hecho. El monolito ya puede llamar a Inventario y a Pagos por red, y cada uno se elige con su propia propiedad (sección 13). Los reintentos, el límite de llamadas simultáneas y el circuit breaker de cada módulo ya están (sección 14). El consumidor ya acota lo que toma en cada `poll` y corta un lote que tarda demasiado (sección 6). Los valores de esos límites todavía no se midieron.
- **Base:** la Saga orquestada del [ADR-003](../adr/ADR-003-saga-orquestada.md).
- **Relacionados:** [inventario.md](inventario.md) y [pagos.md](pagos.md).

## 1. Qué cambia y qué no

Órdenes sigue siendo el orquestador, con los mismos nueve estados, las mismas transiciones y la tabla `saga_pasos`. Lo que cambia es que `obtenerVigente`, `confirmar`, `liberar`, `cobrar` y `revertir` pasan por la red: pueden tardar, fallar o quedar sin respuesta aunque se hayan aplicado.

Los límites que todavía no se midieron van marcados como **propuesta**. Los plazos, reintentos y umbrales que usa el monolito son los valores por defecto de `application.yml` y están en la sección 14; todavía no se midieron con carga.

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

## 4. Cuándo se llama a otro módulo y qué pasa con el offset

El consumidor atiende cada evento en este orden:

1. **Guarda** el cambio de estado en PostgreSQL.
2. **Llama** al otro módulo, por ejemplo `ConfirmarReserva` en Inventario.
3. **Confirma el offset** en Kafka cuando termina de atender el evento.

La llamada ocurre antes de confirmar el offset, pero cada una tiene su plazo (2 s por defecto en `ConfirmarReserva` y en `LiberarReserva`), así que el consumidor no se queda esperando más que eso. Aun así, un lote entero puede sumar mucho: con 50 eventos seguidos y todas las llamadas agotando sus intentos serían unos 745 s, más que los 300 s que Kafka da entre un `poll` y el siguiente. Por eso el consumidor corta el lote al llegar al presupuesto de tiempo (60 s por defecto) y vuelve a leer lo que dejó sin atender; está en la sección 6.

Si el otro módulo no da un resultado (no responde, se acaba el plazo o está saturado), el evento se da por atendido: el consumidor confirma el offset y no lo vuelve a leer. La orden queda en el estado que ya se guardó y la recuperación termina el trabajo. `retomarDetenidas` corre cada 15 s y toma las órdenes que llevan 30 s sin cambios, así que la demora es de 30 a 45 s. Cualquier otra falla sí hace que el evento se lea de nuevo.

Si el monolito cae antes de confirmar el offset, el evento llega otra vez y no cambia nada, porque el cambio de estado está condicionado al estado anterior.

## 5. Pago rechazado: la liberación pendiente

`RECHAZADA` es un estado final, así que si la liberación fallara después de guardar, nadie la volvería a intentar. Por eso la orden lleva una bandera: la columna `ordenes.ordenes.liberacion_pendiente` (`boolean NOT NULL DEFAULT false`), que crea la migración `V3__liberacion_pendiente.sql`. Una restricción solo permite que esté encendida en una orden `RECHAZADA`, y un índice parcial encuentra rápido las que la tienen encendida.

1. La misma sentencia que pasa la orden a `RECHAZADA` enciende `liberacion_pendiente`.
2. En seguida se llama a `LiberarReserva`.
3. Con `LIBERADA` o `YA_LIBRE` se apaga la bandera. `LiberarReserva` es idempotente, así que repetirla no hace daño.
4. Si Inventario no responde, la orden se queda `RECHAZADA` con la bandera encendida y el evento se da por atendido (sección 4).
5. `retomarDetenidas` revisa, además de los estados intermedios, las órdenes `RECHAZADA` con la bandera encendida que llevan 30 s sin cambios, y repite la llamada.

Si Inventario responde `NOT_FOUND` o `TRANSICION_INVALIDA`, reintentar no lo arregla. La recuperación apaga la bandera y escribe un registro de nivel ERROR con `resultado=LIBERACION_ABANDONADA` y el id de la orden, para no reintentar para siempre. Solo lo escribe la llamada que apagó la bandera, así que sale una vez por orden aunque haya varias instancias del monolito. No hay un contador aparte: las métricas que ya existen no cambian.

Entre que se guarda el rechazo y que Inventario libera, la orden ya se ve `RECHAZADA` y el asiento todavía `RESERVADO`. Si Inventario está caído y la reserva vence antes, la expiración libera el asiento y la llamada posterior responde `YA_LIBRE`.

## 6. Llamadas a Inventario

| Operación | Si no hay respuesta |
|---|---|
| `ObtenerReservaVigente` (en `CrearOrden`) | no se crea la orden |
| `ConfirmarReserva` | se repite con la misma `orden_id`; si ya se había aplicado responde `CONFIRMADA` |
| `LiberarReserva` | se repite; si ya se había aplicado responde `YA_LIBRE` |

**`CrearOrden` sin Inventario.** Responde `UNAVAILABLE` con razón `INVENTARIO_NO_DISPONIBLE`, no `INTERNAL`. El comprador puede reintentar con la misma `reserva_id`: hay una sola orden por reserva. Si la orden ya existía, se devuelve sin llamar a Inventario.

**Circuit breaker de Inventario abierto** (detalle en la sección 14):

- `retomarDetenidas` deja para después las órdenes que necesitan Inventario y sigue con las de `PENDIENTE_BOLETO`. Sin esto, las que fallan ocuparían el lote de 50, que se ordena por la última actualización.
- El consumidor sigue leyendo y guardando estados. No consulta el circuito: llama a Inventario igual, el circuito rechaza la llamada sin enviarla y la orden queda en el estado que ya se guardó.
- Cuando el circuito pasa a semiabierto, `retomarDetenidas` hace las llamadas de prueba.

Las llamadas a Inventario tienen su propio límite de llamadas simultáneas (bulkhead), separado del de Pagos.

### Backpressure del consumidor

El consumidor es un solo hilo que atiende los eventos uno tras otro. No hay cola local ni procesamiento en paralelo, así que no acumula trabajo en memoria y el único riesgo es que un lote tarde tanto que Kafka dé al consumidor por caído. Se acota con tres valores, que se pueden cambiar con variables de entorno:

| Variable | Por defecto | Qué hace |
|---|---|---|
| `TICKETERA_ORDENES_SAGA_CONSUMIDOR_MAX_POLL_REGISTROS` | `50` | máximo de eventos por `poll` (`max.poll.records`) |
| `TICKETERA_ORDENES_SAGA_CONSUMIDOR_MAX_POLL_INTERVALO` | `5m` | tiempo máximo entre dos `poll` antes de que Kafka lo dé por caído (`max.poll.interval.ms`) |
| `TICKETERA_ORDENES_SAGA_CONSUMIDOR_PRESUPUESTO_POLL` | `60s` | tiempo de un lote a partir del cual deja de atender eventos |

Los dos primeros se ponen explícitos en el cliente de Kafka y no se dejan al valor por defecto de la biblioteca. Al arrancar se valida que el máximo sea al menos 1, que las dos duraciones sean positivas y que el presupuesto no pase de la mitad del intervalo; si no, el monolito no arranca.

**El presupuesto.** Antes de cada evento, el consumidor mira cuánto lleva el lote. Si ya llegó al presupuesto, deja de atender: confirma el offset de lo que ya atendió y vuelve a la posición del primer evento sin atender en **todas** las particiones que recibió, no solo en la última, para que el siguiente `poll` los entregue otra vez y no se pierda ninguno. Siempre atiende al menos un evento por lote, así que el consumidor avanza aunque cada evento tarde más que el presupuesto. Un lote cortado no hace la pausa de reintento: sigue leyendo enseguida. La mitad del intervalo sirve de margen, porque el último evento que se empieza antes del corte todavía puede tardar su peor caso (unos 15 s) y el reintento de un evento que falla agrega la pausa.

**Qué se ve.** Las series salen con `name="ordenes-saga"` (ver Métricas, en la sección 14): `ticketera_saga_consumidor_lote_seconds`, la duración de cada lote que tuvo eventos, y `ticketera_saga_consumidor_lotes_recortados_total`, los lotes que se cortaron por el presupuesto. Si los recortados suben seguido, Inventario o Pagos están tardando más de lo previsto.

**Por qué no se usa `pause()` y `resume()`.** Se pensó en pausar los tópicos cuando el trabajo se acumulara. Se descartó porque no hay nada que acumular: el consumidor atiende un evento a la vez y no tiene cola. El presupuesto resuelve lo que sí podía pasar, que es tardar demasiado entre dos `poll`.

**Por qué no se pausa al abrirse el circuito.** Se pensó en pausar `pago-aprobado` y `pago-rechazado` cuando Inventario no responde, y se descartó. El estado ya se guarda antes de llamar, así que el consumidor no falla ni se traba por una caída de Inventario. Además, con solo esos dos tópicos en pausa, `reserva-expirada` podría atenderse primero y un pago hecho a tiempo se trataría como tardío.

## 7. Llamadas a Pagos

### Timeout: consultar antes de decidir

Un `DEADLINE_EXCEEDED` o un `UNAVAILABLE` no dicen si el cobro ocurrió. Nunca se pasa a `RECHAZADA` por un timeout y no hace falta un estado nuevo: la orden se queda donde estaba.

La consulta la hace el propio cliente de Pagos, dentro de `cobrar`; el puerto `CobrosDePagos` sigue con solo `cobrar` y `revertir`. Cuando `CobrarOrden` no responde (`UNAVAILABLE`, `DEADLINE_EXCEEDED`, `CANCELLED`, `INTERNAL` o `UNKNOWN`), el cliente llama a `ConsultarPago(orden_id)` con su propio plazo (1 s por defecto):

| `ConsultarPago` | Qué hace el cliente |
|---|---|
| Devuelve el pago | da el cobro por pedido y no lo repite; `pedirCobros` marca `cobro_solicitado_en` y el resultado llega por `PagoAprobado` o `PagoRechazado` |
| `NOT_FOUND PAGO_NO_ENCONTRADO` | lanza `PagosSinRespuesta`: el cobro no se marca y la próxima pasada de `pedirCobros` (cada 1 s) vuelve a llamar a `CobrarOrden` con la misma `orden_id` |
| Tampoco responde | igual que la fila anterior |

Con `RESOURCE_EXHAUSTED` no se consulta: Pagos rechazó la llamada antes de tocar su base, así que el cliente lanza `PagosSinRespuesta` y se vuelve a intentar en la pasada siguiente.

Reintentar es seguro aunque la primera llamada todavía esté en camino, porque Pagos guarda un solo cobro por `orden_id`. Después de un reinicio, Órdenes no recuerda si ya había llamado y vuelve a llamar a `CobrarOrden`, que devuelve el pago existente.

Con `RevertirPago` que no responde se consulta igual: si el pago ya está `REVERTIDO` se sigue con la liberación. En cualquier otro caso, o si la consulta tampoco responde, el cliente lanza `PagosSinRespuesta`, la orden se queda en `COMPENSANDO` y `retomarDetenidas` vuelve a pedir la reversión.

`FAILED_PRECONDITION COBRO_DISTINTO` es un error del llamador: Pagos ya tiene un cobro de esa orden con otros datos. El cliente lo registra como ERROR y no lo repite; `pedirCobros` marca el cobro como pedido. La orden se queda en `PENDIENTE_PAGO`: avanza solo si llega el evento del pago que Pagos ya tiene y, si no llega, expira cuando vence la reserva.

### `RevertirPago` responde `SIN_PAGO_APROBADO`

Es un resultado, no un error de gRPC: Pagos no tiene un pago aprobado de esa orden, así que no hay nada que devolver. El cliente escribe un registro ERROR con `resultado=SIN_PAGO_APROBADO` y lanza `ReversionSinPago`. Lo escribe una sola vez por orden en cada proceso, porque recuerda en memoria las últimas 1000 órdenes; si el monolito se reinicia, puede salir de nuevo.

La orden se queda en `COMPENSANDO`. No pasa a `COMPENSADA`, porque no se sabe si el dinero se devolvió. Hoy nada más la saca de ahí: `retomarDetenidas` la vuelve a intentar cada 15 s y, como la reversión falla otra vez, cada pasada escribe un registro de nivel ERROR con `resultado=REINTENTO` (distinto del ERROR de `SIN_PAGO_APROBADO`, que sale una sola vez). Una persona tiene que revisarla.

### Circuit breaker de Pagos abierto

Detalle en la sección 14.

- `pedirCobros` **no llama**: si Pagos no está disponible no consulta las órdenes, y si deja de estarlo a mitad de la pasada corta ahí. La orden queda en `PENDIENTE_PAGO`; si Pagos vuelve antes de que venza la reserva se cobra en una pasada siguiente, y si no, pasa a `EXPIRADA` con `ReservaExpirada`.
- Las órdenes en `COMPENSANDO` esperan en ese estado y `retomarDetenidas` las vuelve a intentar cuando Pagos e Inventario están disponibles. Ningún reembolso se pierde.
- Las reservas, las consultas y `CrearOrden` siguen funcionando.

### Bulkhead de Pagos

`CobrarOrden` y `RevertirPago` comparten un límite de llamadas simultáneas por réplica (10 por defecto), aparte del de Inventario. `ConsultarPago` no tiene uno propio: se hace dentro de la llamada protegida de `CobrarOrden` o de `RevertirPago`. Estas llamadas no corren en los hilos que atienden gRPC: `cobrar` lo llama `pedirCobros`, `revertir` lo llaman `retomarDetenidas` y el consumidor de Kafka (cuando llega un pago tardío o la reserva ya no está vigente), y `ConsultarPago` va dentro de las dos. El servicio gRPC de órdenes (`CrearOrden` y `ConsultarOrden`) no usa el puerto de cobros. Así, un Pagos lento puede demorar esos procesos y al consumidor, pero no deja sin atención a las compras ni a las consultas.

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
| Orden sin cobro pedido | `pedirCobros`, mientras su reserva siga vigente |
| Orden en un estado intermedio | `retomarDetenidas` |
| Orden `RECHAZADA` con `liberacion_pendiente` | `retomarDetenidas` |
| Evento sin offset confirmado | el consumidor, que lo vuelve a leer |

El circuit breaker vive en memoria y arranca cerrado. Los eventos repetidos se descartan por `eventId` con Redis; si Redis no está, el cambio condicionado en PostgreSQL evita que se apliquen dos veces ([ADR-005](../adr/ADR-005-idempotencia-de-consumidores.md)).

## 10. El boleto va después de confirmar el asiento

A `PENDIENTE_BOLETO` solo se llega cuando `ConfirmarReserva` respondió `CONFIRMADA`, y solo desde ahí se pide el boleto. Una respuesta perdida o un error no alcanzan para emitirlo.

## 11. Correlación

- La orden guarda el `x-correlation-id` de `CrearOrden`, y los procesos periódicos lo vuelven a abrir.
- El consumidor lo toma del header del mensaje.
- Un interceptor de **cliente** gRPC lo envía a Inventario y a Pagos.
- `ReservaExpirada` nace de un proceso sin petición, así que lleva un id nuevo, y el renglón de `saga_pasos` que provoca no comparte el id de la compra.

## 12. Pruebas esperadas

`SagaPorGrpcTest` recorre la Saga con el monolito real, PostgreSQL y dos servidores de prueba por la red: el flujo feliz, Inventario sin respuesta al confirmar, Pagos sin respuesta con pago y sin pago, el rechazo con la liberación pendiente, el pago tardío y el circuito de Pagos abierto. Los eventos los entrega llamando al orquestador, sin Kafka.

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

## 13. Elegir dónde corren Inventario y Pagos

Cada módulo se elige con su propia propiedad: `ticketera.inventario.destino` y `ticketera.pagos.destino` (variables `TICKETERA_INVENTARIO_DESTINO` y `TICKETERA_PAGOS_DESTINO`). Los valores son `en-proceso`, que es el de por defecto, y `grpc`, escritos en minúsculas. Cualquier otro valor (incluso `GRPC` o vacío) hace que el monolito no arranque. El mensaje nombra la propiedad (por ejemplo `ticketera.pagos.destino`) y la acción pide corregir la variable de entorno (`TICKETERA_PAGOS_DESTINO` o `TICKETERA_INVENTARIO_DESTINO`) o quitarla para usar `en-proceso`.

Con `grpc`, el monolito no migra ni usa el esquema de ese módulo, no publica su outbox y no arranca sus procesos periódicos. Cada cliente usa su propio canal, con su dirección, su balanceo y sus plazos (`ticketera.inventario.grpc.*` y `ticketera.pagos.grpc.*`). Los plazos de Pagos por defecto son 2 s para cobrar, 2 s para revertir y 1 s para consultar.

**`TICKETERA_PAGOS_MODO` se ignora con `grpc`.** Ese modo (aprobar, rechazar, aprobar tarde) es el de la pasarela simulada que corre dentro del monolito. Con `grpc` esa pasarela no está aquí, y el modo se controla en el servicio de Pagos.

**Cambiar a `grpc` con compras en curso no está soportado.** El servicio de Pagos usa su propia base y no ve los pagos que el monolito ya guardó en su esquema `pagos`. Si hay compras a medias, pasa esto:

- Una orden que ya tenía su pago en el monolito, y que hay que compensar, recibe `SIN_PAGO_APROBADO` y se queda en `COMPENSANDO` (sección 7).
- Los eventos que quedaron sin publicar en `pagos.outbox` ya no los publica nadie, así que las órdenes que los esperaban no reciben su `PagoAprobado` y pueden expirar aunque el pago se hiciera.
- Un pago en modo tardío que todavía no se aprobó ya no se aprueba, porque el proceso que lo aprobaba está apagado.

Por eso el cambio se hace solo cuando no hay compras en curso: ninguna orden en `PENDIENTE_PAGO` ni en un estado intermedio, y ningún pago tardío esperando. Volver de `grpc` a `en-proceso` tiene el problema contrario si el servicio ya recibió pagos.

## 14. Cuando Pagos o Inventario no responden

Esto aplica con el destino `grpc`. Con `en-proceso` no hay red, así que no hay protección ni métricas de resiliencia.

### Qué se protege y con qué

Cada llamada a Pagos o a Inventario pasa, de afuera hacia adentro, por tres capas y después llega a gRPC:

1. **Reintento.** Si Pagos o Inventario no dieron un resultado, se vuelve a intentar.
2. **Límite de llamadas simultáneas** (bulkhead). Deja pasar 10 llamadas a la vez por servicio y no espera: la que sobra se rechaza al instante.
3. **Circuit breaker.** Si está abierto, rechaza la llamada sin enviarla.
4. La llamada gRPC, con su plazo.

Cada intento vuelve a pasar por el límite y por el circuito. Pagos e Inventario tienen cada uno el suyo, así que lo que le pase a uno no frena al otro.

| Operación | Módulo | Plazo por intento | Peor caso con reintento |
|---|---|---|---|
| `CobrarOrden` | Pagos | 2 s, más 1 s de `ConsultarPago` si no responde | 6.3 s |
| `RevertirPago` | Pagos | 2 s, más 1 s de `ConsultarPago` si no responde | 6.3 s |
| `ObtenerReservaVigente` | Inventario | 1 s | 2.3 s |
| `ConfirmarReserva` | Inventario | 2 s | 4.3 s |
| `LiberarReserva` | Inventario | 2 s | 4.3 s |

Los valores por defecto son los mismos para los dos módulos (`ticketera.resiliencia.pagos.*` y `ticketera.resiliencia.inventario.*`, o la variable `TICKETERA_RESILIENCIA_<PAGOS|INVENTARIO>_<NOMBRE>`):

| Qué | Valor |
|---|---|
| Intentos | 2 en total |
| Espera entre intentos | 200 ms, con factor 2 y variación de 50 %: queda entre 100 y 300 ms |
| Llamadas simultáneas | 10, sin espera |
| Ventana del circuito | las últimas 20 llamadas, y no decide antes de tener 10 |
| El circuito se abre | con 50 % de fallas o con 50 % de llamadas de más de 1 s |
| Abierto | 10 s; después pasa solo a semiabierto y deja pasar 3 llamadas de prueba |

El peor caso son los dos intentos con su plazo completo más la espera más larga entre ellos (300 ms). Lo que Inventario responde como resultado de negocio (`ARGUMENTO_INVALIDO`, `NO_ENCONTRADO`, `RESERVA_NO_VIGENTE`, `TRANSICION_INVALIDA`) y `ReversionSinPago` de Pagos no se reintentan y no cuentan como falla del circuito. Se reintenta solo cuando el cliente lanzó `PagosSinRespuesta` o `InventarioSinRespuesta`, y no cuando el código es `RESOURCE_EXHAUSTED`: un servicio saturado no mejora si se le insiste.

### Qué ve la Saga

Con el circuito abierto o el límite lleno, el cliente lanza `PagosSinRespuesta` o `InventarioSinRespuesta` sin llamar al servicio, con código `UNAVAILABLE` (circuito) o `RESOURCE_EXHAUSTED` (límite). Es la misma excepción que cuando se acaba el plazo, así que la Saga la trata igual: la orden se queda en el estado que ya tenía guardado y nada se pierde. El consumidor confirma el evento (sección 4) y la orden se retoma en una pasada posterior de `pedirCobros` o de `retomarDetenidas`, cuando el circuito deja pasar llamadas otra vez.

### `disponible()`

Los puertos `CobrosDePagos` y `ReservasDeInventario` tienen un método `disponible()`. Con el circuito abierto devuelve `false`; cerrado o semiabierto devuelve `true`. Con el destino `en-proceso` siempre es `true`, porque no hay red. Solo lo consultan `pedirCobros` y `retomarDetenidas`, a través del orquestador; el consumidor no lo usa.

- **`pedirCobros`**: con Pagos no disponible se omite entera y ni siquiera consulta las órdenes. Si Pagos deja de estar disponible a mitad de la pasada, corta en esa orden. Si una orden no obtiene respuesta pero el circuito sigue cerrado, sigue con la siguiente: una falla aislada no detiene el lote.
- **`retomarDetenidas`**: pide a la base solo las órdenes que puede avanzar con lo que está disponible. El filtro va en la consulta (`estado IN (...)`) y no después, porque el lote de 50 se ordena por última actualización y las órdenes que hoy no se pueden atender lo llenarían. Si Inventario no está disponible, tampoco reintenta las liberaciones pendientes.

| Pagos | Inventario | Estados que se atienden |
|---|---|---|
| disponible | disponible | `PAGO_APROBADO`, `CONFIRMANDO_ASIENTO`, `PENDIENTE_BOLETO`, `COMPENSANDO` |
| no disponible | disponible | `PAGO_APROBADO`, `CONFIRMANDO_ASIENTO`, `PENDIENTE_BOLETO` |
| disponible | no disponible | `PENDIENTE_BOLETO` |
| no disponible | no disponible | `PENDIENTE_BOLETO` |

`PAGO_APROBADO` y `CONFIRMANDO_ASIENTO` necesitan a Inventario. `COMPENSANDO` necesita a los dos, porque revierte el pago y libera el asiento. `PENDIENTE_BOLETO` no necesita a ninguno de los dos. Con Pagos caído sigue atendiéndose `CONFIRMANDO_ASIENTO`, porque confirmar solo necesita a Inventario. Si `ConfirmarReserva` responde `NO_VIGENTE`, la orden se guarda como `COMPENSANDO` y, en la misma llamada, el orquestador intenta revertir el pago. Con Pagos caído ese intento se rechaza sin salir a la red, la orden se queda en `COMPENSANDO` y no se pierde nada: `retomarDetenidas` la vuelve a tomar cuando Pagos e Inventario están disponibles.

### Qué se registra

- **WARN**, uno por llamada que falló, escrito al terminar los intentos y sin traza. Lleva `servicio`, `operacion`, `codigo`, `intentos` (los que llegaron al servicio) y `circuito`. Sale cuando la falla fue real, es decir, cuando Pagos o Inventario no respondieron y se agotaron los intentos. También sale, una sola vez, si un intento falló de verdad y el siguiente se rechazó porque el circuito se abrió o el límite se llenó: lleva el código y los intentos de la falla real. Un rechazo local sin una falla real antes en la misma llamada (el circuito ya estaba abierto, o el límite ya estaba lleno) no escribe ningún WARN; con el límite lleno solo sube el contador de rechazos (ver Métricas, más abajo). Un resultado de negocio tampoco escribe nada. Además, cuando el circuito se abre se escribe un WARN (`Cambió el estado del circuito`), y los otros cambios de estado salen como INFO.
- **DEBUG**, una sola vez por pasada, cuando `pedirCobros` o `retomarDetenidas` omiten o recortan lo que hacen porque un circuito está abierto.
- **ERROR**, solo para fallas inesperadas: cualquier excepción que no sea `PagosSinRespuesta` ni `InventarioSinRespuesta` sale con su traza y `resultado=REINTENTO`. Por eso `ReversionSinPago` sigue escribiendo su ERROR en cada pasada (sección 7), junto con `LIBERACION_ABANDONADA` (sección 5).

`CrearOrden` con Inventario sin respuesta sigue respondiendo `UNAVAILABLE` con razón `INVENTARIO_NO_DISPONIBLE` (sección 6) y no escribe un registro propio. Lo que queda en el registro depende del caso: si Inventario falló de verdad y se agotaron los intentos, el WARN de la llamada; si el primer intento falló y el siguiente se rechazó por el circuito o el límite, ese mismo WARN, con el código de la falla real; y si el circuito ya estaba abierto o el límite ya estaba lleno, ningún WARN en esa llamada (el circuito dejó el suyo cuando se abrió, y el límite lleno solo cuenta en el contador).

### Métricas

Las series salen por el puerto 8081, en `/actuator/prometheus`. Son las de Resilience4j (estado y tasa de fallas del circuito, llamadas no permitidas, llamadas con reintento, cupos del límite) y un contador propio de las llamadas que rechazó el límite (`ticketera_resiliencia_bulkhead_rechazos_total`). Todas llevan la etiqueta `name` con el valor `pagos` o `inventario`. Con un destino en el mismo proceso no aparece ninguna serie de ese módulo.

El consumidor de la Saga agrega dos series propias, con `name="ordenes-saga"`: `ticketera_saga_consumidor_lote_seconds` (un histograma de la duración de cada lote que tuvo eventos, con buckets de 1, 5, 15, 30, 60, 120 y 300 s) y `ticketera_saga_consumidor_lotes_recortados_total` (un contador de los lotes que se cortaron por el presupuesto, sección 6). Un `poll` vacío no se mide.

## 15. Por confirmar

- Los plazos, reintentos, umbrales y límites de los dos circuit breakers y bulkheads, con una prueba de carga (los de la sección 14 son los valores por defecto).
- El presupuesto de 60 s por lote y los 50 eventos por `poll` del consumidor, con una prueba de carga. Las cifras de 15 s por evento y 745 s por lote son cuentas con los plazos por defecto, no mediciones.
- Si el intervalo de 5 minutos entre `poll` conviene cambiarlo cuando haya valores medidos.
