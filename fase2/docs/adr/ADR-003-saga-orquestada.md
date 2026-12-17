# ADR-003: Saga orquestada desde Órdenes para la compra

- **Estado:** aceptado (revisado el 2026-12-12)
- **Fecha:** 2026-12-11

## Contexto

Una compra pasa por cuatro módulos, cada uno con su propio esquema en PostgreSQL:

- **Inventario** reserva el asiento y después lo vende.
- **Órdenes** registra la compra.
- **Pagos** cobra.
- **Notificaciones** emite el boleto con su QR.

Ninguna transacción abarca los cuatro esquemas y Kafka a la vez, y en la Fase 2 algunos módulos saldrán a servicios aparte ([ADR-004](ADR-004-extraccion-fase2.md)). Por eso la compra avanza en pasos locales, cada uno con su propia transacción. Si un paso posterior falla, hay que deshacer los anteriores con una compensación.

La variante del grupo 23 fija el tipo: **Saga orquestada**. Este ADR registra cómo se implementa y qué alternativas se descartaron en cada decisión. Los casos que tiene que resolver son:

- **Pago rechazado:** el asiento vuelve a estar disponible.
- **Pago tardío:** el pago se aprueba después de que la reserva venció (a los 10 minutos). El dinero se devuelve y no se emite boleto.
- **Infraestructura caída:** con Kafka detenido, Redis vaciado o el monolito reiniciado a mitad de una compra, la compra termina igual cuando todo vuelve.
- **Eventos repetidos:** ningún paso se da dos veces.

## Factores de decisión

1. **Nunca un boleto sin asiento vendido, y nunca un pago tardío sin devolver.**
2. **Reanudable:** después de cualquier caída, la compra sigue desde el último paso guardado.
3. **Diagnóstico en vivo:** saber con una consulta SQL en qué paso está una compra y por qué terminó como terminó.
4. **El comprador no espera a la pasarela:** `CrearOrden` responde sin esperar el resultado del cobro.
5. **Preparada para la Fase 2:** sacar un módulo a otro servicio debe cambiar adaptadores, no la lógica de la compra.

## Alternativas consideradas

### Tipo de Saga

| Alternativa | A favor | En contra |
|---|---|---|
| **A. Orquestada** (la que pide la variante) | un solo módulo decide el paso siguiente y la compensación; el estado de una compra está en una fila | Órdenes depende de los otros tres módulos |
| B. Coreografía | módulos menos acoplados | la lógica de la compra queda repartida en consumidores de cuatro módulos; saber en qué va una compra exige juntar eventos; Inventario y Notificaciones tendrían que escuchar los eventos de Pagos |

### Dónde se guarda el estado de la Saga

| Alternativa | A favor | En contra |
|---|---|---|
| **A. El estado de la orden es el paso de la Saga**, con un historial en `ordenes.saga_pasos` | una sola fuente de verdad; cada paso es un `UPDATE` condicionado | `EstadoOrden` necesita estados intermedios que el comprador ve como `EN_PROCESO` |
| B. Una tabla de Saga aparte de la orden | separa el proceso del dato | dos filas que hay que mantener coherentes en cada paso |
| C. Un motor de flujos externo | reintentos y vistas incluidos | otra pieza de infraestructura que levantar y operar para una sola Saga |

### Cómo se comunican el orquestador y los módulos

| Alternativa | A favor | En contra |
|---|---|---|
| **A. Órdenes por puerto en el mismo proceso; respuestas que tardan, por Kafka** | los pasos que no esperan a nadie no dependen de Kafka; cada puerto es una interfaz que en la Fase 2 cambia de adaptador | dos mecanismos que entender |
| B. Comandos y respuestas, todos por Kafka | igual que entre servicios separados | con Kafka detenido no avanza ningún paso; un tópico de comando y uno de respuesta por cada paso; más latencia |
| C. Todo síncrono por puertos | lo más simple | el pago tardío llega 10 minutos y medio después y no cabe en una llamada; el vencimiento de una reserva es un evento, no una respuesta |

### Quién pide el cobro

| Alternativa | A favor | En contra |
|---|---|---|
| A. `CrearOrden` llama a Pagos dentro del RPC | una llamada menos | el comprador espera a la pasarela; si el monolito cae entre guardar la orden y cobrar, la orden se queda sin cobro |
| B. Pagos consume `orden-creada` | desacoplado | es coreografía; el primer paso depende de Kafka |
| **C. Una tarea pide el cobro de las órdenes que todavía no lo tienen** | si el monolito cae, lo que no quedó anotado se vuelve a pedir; `CrearOrden` responde de inmediato | hasta 1 s de espera; una consulta periódica |

## Decisión

Usar en cada caso la **alternativa marcada en negrita**. El orquestador es `OrquestadorDeCompra`, en el módulo Órdenes del monolito. Es el único que decide el paso siguiente y las compensaciones: Inventario, Pagos y Notificaciones no reaccionan a eventos de otros módulos para la compra.

### Estados

El estado de la orden (`EstadoOrden`) es el estado de la Saga. El dominio rechaza cualquier transición que no esté en el diagrama:

```mermaid
stateDiagram-v2
    [*] --> PENDIENTE_PAGO: CrearOrden
    PENDIENTE_PAGO --> PAGO_APROBADO: pago-aprobado
    PENDIENTE_PAGO --> RECHAZADA: pago-rechazado, se libera la reserva
    PENDIENTE_PAGO --> EXPIRADA: reserva-expirada
    PAGO_APROBADO --> CONFIRMANDO_ASIENTO
    CONFIRMANDO_ASIENTO --> PENDIENTE_BOLETO: Inventario responde CONFIRMADA
    CONFIRMANDO_ASIENTO --> COMPENSANDO: Inventario responde NO_VIGENTE
    PENDIENTE_BOLETO --> COMPLETADA: Notificaciones emite el boleto
    EXPIRADA --> COMPENSANDO: pago-aprobado tardío
    COMPENSANDO --> COMPENSADA: se revierte el pago y se libera la reserva
    COMPLETADA --> [*]
    RECHAZADA --> [*]
    COMPENSADA --> [*]
```

`EXPIRADA` es final, salvo que después llegue un pago tardío. Los estados intermedios son `PAGO_APROBADO`, `CONFIRMANDO_ASIENTO`, `PENDIENTE_BOLETO` y `COMPENSANDO`.

### Órdenes por puerto, respuestas por Kafka

- **Puertos que usa el orquestador:**
  - `CobrosDePagos`: `cobrar` y `revertir`, sobre `CobrarOrden` y `RevertirPago`.
  - `ReservasDeInventario`: `confirmar` y `liberar`, sobre `GestionReservas`.
  - `BoletosDeNotificaciones`: `emitir` y `codigoQr`, sobre `EmitirBoleto` y `ConsultarBoleto`.

  Todas las llamadas son idempotentes, así que repetir un paso después de una caída es seguro.
- **Eventos que consume:** `pago-aprobado`, `pago-rechazado` y `reserva-expirada`, con el grupo `ordenes-saga`. Llegan a Kafka desde las Outbox de Pagos e Inventario por el publicador único ([ADR-006](ADR-006-publicacion-de-eventos-con-relay-unico.md)).

### Cada paso se guarda antes del siguiente

Cada paso es un cambio condicionado. En la misma sentencia se escribe su renglón en el historial:

```sql
WITH movida AS (
    UPDATE ordenes.ordenes SET estado = :hacia, actualizada_en = :ahora,
        liberacion_pendiente = (CAST(:hacia AS text) = 'RECHAZADA')
    WHERE orden_id = :orden AND estado = :desde
    RETURNING orden_id)
INSERT INTO ordenes.saga_pasos (orden_id, desde, hacia, motivo, ocurrido_en, correlation_id)
SELECT orden_id, :desde, :hacia, :motivo, :ahora, :correlacion FROM movida
```

`:correlacion` es la correlación abierta en ese momento, la del evento o la de la orden si el paso lo da una tarea. La columna `liberacion_pendiente` queda encendida solo cuando el paso lleva a `RECHAZADA`; en cualquier otro paso se apaga. Si el `UPDATE` cambia 0 filas, otro proceso ya dio ese paso: el orquestador relee la orden y sigue desde donde quedó. Después de guardar un paso, el orquestador llama al módulo siguiente. Así, una caída deja la orden en un paso conocido.

### Qué hace avanzar a la Saga

| Disparador | Cuándo | Qué hace |
|---|---|---|
| Tarea `pedirCobros` | cada 1 s | pide el cobro de las órdenes en `PENDIENTE_PAGO` con `cobro_solicitado_en` vacío y con la reserva vigente (`reserva_expira_en` posterior a la hora actual), y lo anota. Si se pide dos veces, Pagos cobra una sola vez por su `UNIQUE (orden_id)` |
| Consumidor `ordenes-saga` | al llegar un evento | confirma el offset a mano después de atenderlo. Si el otro módulo no da un resultado (no responde, se acaba el plazo o está saturado), confirma igual y la recuperación termina el paso; cualquier otra falla hace que vuelva a leer el mismo evento. Descarta repetidos por `eventId` con Redis ([ADR-005](ADR-005-idempotencia-de-consumidores.md)) |
| Tarea `retomarDetenidas` | cada 15 s | retoma las órdenes que llevan 30 s sin cambios en un estado intermedio |

Los intervalos se configuran con `ticketera.ordenes.saga.intervalo-cobros`, `ticketera.ordenes.saga.intervalo-recuperacion` y `ticketera.ordenes.saga.detenida-tras`.

### Compensaciones

| Situación | Qué hace el orquestador | Estado final |
|---|---|---|
| Pago rechazado | `liberar` la reserva | `RECHAZADA` |
| La reserva vence antes del pago | nada que deshacer | `EXPIRADA` |
| Pago aprobado con la orden ya `EXPIRADA` (pago tardío) | `revertir` el pago y `liberar` la reserva, que no hace nada si ya venció | `COMPENSADA` |
| Pago aprobado, pero Inventario responde `NO_VIGENTE` al confirmar | `revertir` el pago y `liberar` la reserva | `COMPENSADA` |

El pago tardío llega por cualquiera de los dos caminos. Por el primero, si `reserva-expirada` se atendió antes que el pago. Por el último, si el pago llega primero: entonces la confirmación encuentra la reserva vencida.

### Correlación

La orden guarda el `x-correlation-id` de `CrearOrden`. Las tareas lo reabren y el consumidor lo toma del header del mensaje. Así, el mismo id aparece en la orden, en `pagos.outbox`, en `ordenes.saga_pasos` y en el boleto.

### Secuencia de una compra aprobada

El diagrama del documento técnico ([Secuencia-compra.png](../diagramas/Secuencia-compra.png)) muestra los tres caminos de la compra. Este muestra por dónde viaja cada mensaje:

```mermaid
sequenceDiagram
    autonumber
    actor C as Comprador
    participant O as Órdenes (orquestador)
    participant P as Pagos
    participant K as Kafka
    participant I as Inventario
    participant N as Notificaciones
    C->>O: CrearOrden(reserva_id, clave_idempotencia)
    O-->>C: orden en PENDIENTE_PAGO
    Note over O: tarea pedirCobros, cada 1 s
    O->>P: cobrar(orden)
    Note over P: PagoAprobado en pagos.outbox
    P->>K: el publicador lo lleva a pago-aprobado
    K->>O: pago-aprobado (grupo ordenes-saga)
    Note over O: PAGO_APROBADO, luego CONFIRMANDO_ASIENTO
    O->>I: confirmar(reserva_id, orden_id)
    I-->>O: CONFIRMADA, asiento VENDIDO
    Note over O: PENDIENTE_BOLETO
    O->>N: emitir(orden)
    N-->>O: boleto_id
    Note over O: COMPLETADA
    C->>O: ConsultarOrden(orden_id)
    O->>N: codigoQr(orden_id)
    O-->>C: COMPLETADA, boleto_id, codigo_qr
```

### Por qué funciona

1. **Ningún paso se da dos veces.** Dos procesos que intentan el mismo paso compiten por la misma fila. PostgreSQL los pone en fila, el segundo vuelve a evaluar `estado = :desde` y no cambia nada.
2. **Un evento repetido no hace daño, aunque Redis se vacíe.** Redis evita repetir trabajo en el caso normal. Si el evento pasa igual, la orden ya no está en el estado que el evento esperaba, así que no se mueve, y las llamadas que se repitan son idempotentes.
3. **Una caída a mitad de una compra no la pierde.** El paso quedó guardado antes de la llamada siguiente, y `retomarDetenidas` sigue desde ahí. Si la caída fue atendiendo un evento, el offset no se confirmó y Kafka lo vuelve a entregar. Pero eso pasa hasta que el grupo recupera sus particiones, unos 45 s después en la prueba de reinicio. Para entonces la tarea ya terminó la orden, y el evento repetido no da ningún paso.
4. **No hay boleto sin asiento vendido.** `EstadoOrden` no permite pasar de `PAGO_APROBADO` a `PENDIENTE_BOLETO`. El único camino pasa por `CONFIRMANDO_ASIENTO` con la respuesta `CONFIRMADA`, y Inventario solo confirma una reserva activa y vigente ([ADR-002](ADR-002-estrategia-contra-sobreventa.md)).

## Evidencia

**Pruebas automáticas** (`./mvnw verify`, 348 pruebas en total y 0 fallas, 2026-12-11):

- `OrquestadorDeCompraTest` (11 pruebas, sin infraestructura). Entre ellas:
  - `elBoletoSePideSoloDespuesDeVenderElAsiento`
  - `unPagoQueLlegaConLaOrdenExpiradaSeRevierteSinTocarElAsiento`
  - `elPagoAprobadoRepetidoNoRepiteNingunPaso`
  - `laRecuperacionRetomaUnaOrdenQueSeDetuvoEnMedio`
  - `siFallaLaEmisionLaOrdenEsperaEnPendienteBoletoYLaRecuperacionLaTermina`
  - `siFallaLaReversionLaOrdenSigueCompensandoHastaQueSeRepita`
- `PasosDeSagaJdbcTest` (9 pruebas, con PostgreSQL 18.7 en Testcontainers). En `veinteProcesosIntentanElMismoPasoYSoloUnoLoDa`, 20 hilos intentan el mismo paso: 1 lo da y el historial queda con 1 renglón.
- `ConsumidorDeLaSagaTest` (5 pruebas): confirma el offset después de atender, vuelve a leer el evento si falla, no atiende dos veces un repetido y salta un mensaje que no se puede deserializar.
- `EventosDeLaSagaTest` (5 pruebas): lee los registros Avro de los tres tópicos con los `.avsc` del repositorio.

**Flujo completo en Compose** (2026-12-11). Se usó el script de Operación `pruebas/flujo/flujo_compra.py`, con 72 asientos sembrados. Las horas son las de PostgreSQL, en UTC. Los casos que no aplican a un modo de la pasarela se reportan como omitidos.

| Modo de la pasarela | Resultado del flujo | Pasos de la orden |
|---|---|---|
| `APROBAR` | 11 pasan, 0 fallan, 3 omitidos | `COMPLETADA` con boleto y QR 1.1 s después de crearse (03:00:02.828 a 03:00:03.910), en cuatro pasos. El mismo id de correlación aparece en la orden, el pago, los pasos y el boleto |
| `RECHAZAR` | 10 pasan, 0 fallan, 2 omitidos | `PENDIENTE_PAGO` a `RECHAZADA` con motivo `PAGO_RECHAZADO:TARJETA_RECHAZADA`. Pago `RECHAZADO`, reserva `LIBERADA`, asiento `DISPONIBLE` |
| `APROBAR_TARDE` | 10 pasan, 0 fallan, 2 omitidos | `EXPIRADA` (03:11:21.620), `COMPENSANDO` por `PAGO_TARDIO` (03:11:46.660) y `COMPENSADA` por `PAGO_REVERTIDO` (03:11:46.665). Pago `REVERTIDO`, asiento `DISPONIBLE`, 0 boletos |
| `APROBAR`, con Kafka detenido de 03:12:30 a 03:13:38 | la prueba de compra falla por tiempo, como se esperaba | La orden espera en `PENDIENTE_PAGO` con 1 fila sin publicar en `pagos.outbox`. A las 03:13:57 queda `COMPLETADA`, con sus cuatro pasos y 0 filas sin publicar |

**Reinicio del monolito a mitad de una compra en Compose** (2026-12-12, [evidencia](../evidencias/saga/LEEME.md)). El script `pruebas/saga/reinicio_a_mitad.py` hace lo siguiente:

1. Lanza 20 o 30 compras a la vez.
2. Manda `SIGKILL` al monolito cuando la segunda orden deja `PENDIENTE_PAGO`.
3. Deja el monolito abajo 20 s y lo vuelve a arrancar.
4. Verifica cada orden en PostgreSQL.

De 6 corridas, en 3 la caída dejó una orden a la mitad. En las otras 3 cayó entre dos órdenes y se reportan como no concluyentes. La única de esas que verificó el estado final, 044045Z, terminó bien.

| Corrida | Al caer el monolito | La orden cortada | Después del arranque |
|---|---|---|---|
| 043458Z, 30 compras | 7 `COMPLETADA`, 1 `PENDIENTE_BOLETO`, 22 `PENDIENTE_PAGO` | último paso 04:35:00.825 | `retomarDetenidas` la completa a las 04:35:40.147. Kafka entrega otra vez su evento a las 04:35:46.172 y no da ningún paso |
| 043954Z, 20 compras | 3 `COMPLETADA`, 1 `CONFIRMANDO_ASIENTO`, 16 `PENDIENTE_PAGO` | último paso 04:39:57.340 | `retomarDetenidas` vende el asiento y la completa a las 04:40:36.291. Kafka entrega otra vez su evento a las 04:40:42.708 y no da ningún paso |
| 044134Z, 20 compras | 8 `COMPLETADA`, 1 `CONFIRMANDO_ASIENTO`, 11 `PENDIENTE_PAGO` | último paso 04:41:36.572 | `retomarDetenidas` vende el asiento y la completa a las 04:42:15.450. Kafka entrega otra vez su evento a las 04:42:21.855 y no da ningún paso |

En las tres corridas, todas las órdenes quedaron `COMPLETADA`. Cada una tiene:

- un pago `APROBADO`;
- una reserva `CONFIRMADA` y un asiento `VENDIDO`;
- un boleto;
- cuatro pasos sin repetir, con la correlación de su compra.

Las órdenes que esperaban en `PENDIENTE_PAGO` las completó el consumidor con sus eventos sin offset confirmado.

Para ver los pasos de una compra:

```sql
SELECT desde, hacia, motivo, ocurrido_en, correlation_id
FROM ordenes.saga_pasos WHERE orden_id = '<orden>' ORDER BY id;
```

## Consecuencias

- **Positivas:**
  - Una consulta muestra en qué va cualquier compra y por qué terminó como terminó.
  - El estado vive en PostgreSQL: la compra sobrevive a Kafka detenido, a Redis vacío y a reinicios del monolito.
  - `CrearOrden` responde sin esperar a la pasarela, y `ConsultarOrden` muestra el avance.
  - Las reglas de la compra están en un solo caso de uso, con pruebas que no necesitan infraestructura.
- **Negativas:**
  - Órdenes depende de los puertos de los otros tres módulos. El [ADR-004](ADR-004-extraccion-fase2.md) lo cuenta como el módulo más difícil de extraer.
  - Hay latencia: hasta 1 s hasta que se pide el cobro, más el viaje del resultado por Kafka. La compra aprobada medida tardó 1.1 s de `CrearOrden` a `COMPLETADA`.
  - Una orden cortada por una caída espera la primera pasada de `retomarDetenidas`, 15 s después del arranque. En la prueba de reinicio fueron unos 18 s desde `docker start`.
  - Dos tareas consultan PostgreSQL periódicamente, cada 1 s y cada 15 s. Cada una usa un índice parcial (`ordenes_sin_cobro` y `ordenes_en_proceso`) que solo contiene las órdenes que le interesan.
  - Con varias instancias del monolito, las tareas corren en todas. El `UPDATE` condicionado y el `UNIQUE (orden_id)` de Pagos mantienen el resultado correcto, pero se repite trabajo.
- **Para la Fase 2:** los puertos pasan a ser clientes gRPC o comandos por Kafka. El orquestador, los estados y `saga_pasos` no cambian, y como cada llamada ya es idempotente, se puede reintentar por red.

## Seguimiento

- Revisado y aceptado el 2026-12-12.
