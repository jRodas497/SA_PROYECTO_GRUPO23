# ADR-008: Relay del outbox compartido entre el monolito e Inventario

- **Estado:** aceptado. Complementa al [ADR-006](ADR-006-publicacion-de-eventos-con-relay-unico.md), que sigue vigente.
- **Fecha:** 2026-12-15

## Contexto

Según el [ADR-006](ADR-006-publicacion-de-eventos-con-relay-unico.md), cada módulo deja sus eventos en `<modulo>.outbox` y un solo publicador (el relay) los lleva a Kafka. Ese publicador vive dentro del monolito y está pensado para una sola instancia.

Al extraer Inventario ([ADR-007](ADR-007-servicios-extraidos-y-lenguajes.md)) cambian dos cosas:

- La tabla `inventario.outbox` pasa a otra base, y el monolito ya no debe leer las tablas de Inventario.
- Inventario va a correr con dos o más réplicas, así que habrá varios publicadores sobre la misma tabla.

## Factores de decisión

1. **Cada proceso publica solo la outbox de su base.**
2. **No repetir la lógica** de reintentos, errores y conversión a Avro.
3. **Conservar las garantías:** entrega al menos una vez, el mismo `eventId` al reenviar y orden donde se había prometido.
4. **Cambiar el monolito lo menos posible** mientras sigue atendiendo todo el sistema.
5. **Pagos va en Go**, así que no puede usar código Java.

## Alternativas consideradas

### Dónde queda el publicador

| Alternativa | A favor | En contra |
|---|---|---|
| **A. Módulo Maven compartido** | La lógica y sus pruebas están en un solo lugar | El monolito y el servicio dependen del mismo módulo: un cambio afecta a los dos |
| B. Copia dentro de Inventario | El servicio queda independiente y el monolito no se toca | Dos copias de reintentos y errores que hay que corregir por separado |
| C. El publicador del monolito lee la base de Inventario | No hay código nuevo | El monolito seguiría leyendo tablas de Inventario y dependería de su base. Se descarta |

### Qué entra al módulo

| Alternativa | A favor | En contra |
|---|---|---|
| **A. Solo lo que necesita para publicar:** outbox, eventos, correlación y esquemas Avro | Es un movimiento de clases; la seguridad del monolito no se toca | Inventario copia la validación del token, la correlación de gRPC y los errores |
| B. Además la seguridad, la observabilidad y los errores gRPC | Una sola validación del token para los servicios en Java | `MatrizDePermisos` e `InterceptorDeSeguridad` tendrían que cambiar para recibir los métodos de cada servicio. Y Pagos, en Go, no lo puede usar |

## Decisión

Crear el módulo `fase2/comun-eventos/` con lo que el publicador necesita.

| Entra al módulo | Clases o archivos |
|---|---|
| `ticketera.plataforma.outbox` | `PublicadorDeOutbox`, `PendientesJdbc`, `ProductorKafkaAvro`, `PropiedadesDeEventos`, `RepositorioDePendientes`, `ProductorDeEventos`, `EventoPendiente`, `ResumenDePendientes`, `FalloDeEnvio` |
| `ticketera.plataforma.eventos` | `ConversorDeEventos`, `EsquemasDeEventos`, `ErrorDeConversion` |
| `ticketera.plataforma.observabilidad` | `Correlacion` y `CorrelacionKafka` |
| Esquemas Avro | el jar incluye los `.avsc` de `fase2/avro/`; los archivos no se mueven ni cambian |

Los paquetes Java se mantienen, así que los `import` no cambian.

**Queda fuera:**

- El `OutboxJdbc` de cada módulo, que escribe en su propia tabla.
- La configuración de Spring y `ModulosDePersistencia`: cada proceso arma su publicador y le pasa su lista de esquemas. Inventario pasa solo `inventario`.
- La seguridad, `InterceptorDeCorrelacion` y `ErroresGrpc`. Inventario los copia, con una `MatrizDePermisos` que solo tiene sus métodos.

La seguridad no se comparte por dos motivos. Un módulo Java no le sirve a un servicio en Go en ningún caso, y sacarla obligaría a cambiar el monolito más de lo necesario mientras todavía corre completo.

### Orden con varias réplicas

No hace falta que las réplicas se coordinen. Inventario publica, por cada reserva, **como máximo un evento en cada tópico**: un `ReservaCreada` en `reserva-creada` y, si vence, un `ReservaExpirada` en `reserva-expirada`. No hay dos filas de la misma reserva que puedan adelantarse dentro de un tópico, y entre tópicos el ADR-006 nunca garantizó orden.

Cada réplica toma filas distintas con `FOR UPDATE SKIP LOCKED` dentro de la transacción que las marca. Si una réplica cae después de enviar y antes de marcar, la fila se libera y otra la vuelve a enviar con el mismo `eventId`. Los consumidores la descartan como repetida ([ADR-005](ADR-005-idempotencia-de-consumidores.md)).

Entre reservas distintas, los mensajes de un tópico pueden salir en otro orden que el de creación. Ningún consumidor depende de eso.

Esta regla vale mientras se cumpla la condición de arriba. Si Inventario llega a publicar dos eventos de una misma reserva en un tópico, hay que volver a revisar la decisión.

### Filas pendientes durante el corte

El `eventId` es el `id` de la fila: `OutboxJdbc` usa el mismo valor en la columna y en el contenido, y el publicador lo repite en un header. Copiando las filas con su `id`, un reenvío sigue siendo reconocible.

1. Se detienen las escrituras sobre las tablas de Inventario en la base del monolito.
2. Se espera a que no queden filas **publicables** en `inventario.outbox`. Las abandonadas por error permanente no cuentan, porque nunca dejan de estar pendientes.
3. El monolito quita `inventario` de su lista de esquemas. Eso ocurre al arrancar con la propiedad `ticketera.inventario.destino` en `grpc`.
4. Se copian todas las filas a la base nueva, también las abandonadas, con su `id`, `publicado_en`, `intentos` y `ultimo_error`.
5. Recién entonces arrancan las réplicas de Inventario.

Así nunca hay dos procesos publicando la misma tabla en bases distintas. Si Kafka está caído y no se puede esperar, el corte sigue y las filas pendientes las publica el servicio nuevo.

Las abandonadas se copian para no perder el rastro. El publicador nuevo las sigue ignorando porque conservan sus intentos y su error, siempre que use el mismo `ticketera.eventos.maximo-intentos`.

Si algo se publicara dos veces en la ventana del corte, los consumidores lo descartan por `eventId`. El resto del corte está en [inventario.md](../contratos/inventario.md).

## Consecuencias

- **Positivas:**
  - Los reintentos y el manejo de errores se corrigen en un solo lugar para los dos procesos en Java.
  - Las réplicas de Inventario publican en paralelo sin elegir un líder ni usar bloqueos nuevos.
  - En el monolito cambian la forma de compilar y la lista de esquemas; la lógica de publicación es la misma.
- **Negativas:**
  - Un cambio en `comun-eventos` obliga a volver a probar y desplegar los dos procesos.
  - La validación del token queda duplicada entre el monolito e Inventario.
  - El paquete `observabilidad` queda repartido entre el módulo y cada aplicación.
  - Pagos tiene que escribir su propio publicador en Go con las mismas reglas.
  - Se mueven al módulo `PublicadorDeOutboxTest`, `ProductorKafkaAvroTest`, `ConversorDeEventosTest` y `EsquemasAvroTest`. `PendientesJdbcTest` usa clases de Notificaciones y se queda en el monolito.

## Seguimiento

- La seguridad, el interceptor de correlación y `ErroresGrpc` están duplicados. Cualquier corrección hay que aplicarla en las dos copias; si aparece otro servicio en Java, conviene sacarlos a un módulo.
- La prueba con dos publicadores a la vez sobre `inventario.outbox` ya está hecha (`DosPublicadoresTest`, en el servicio): con 20 reservas y dos eventos por cada una, los dos publican, ningún mensaje se repite y cada reserva queda con uno solo por tópico. Usa PostgreSQL real y un productor de prueba en lugar de Kafka, y no simula caídas.
- Todos los publicadores usan el mismo `client.id` de Kafka (`ticketera-relay`). Conviene distinguirlos para leer las métricas.
- Sigue pendiente del ADR-006 definir cuándo borrar las filas ya publicadas.
