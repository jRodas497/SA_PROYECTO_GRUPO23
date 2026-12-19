# ADR-014: Plazos, reintentos y circuit breaker, con backpressure

- **Estado:** aceptado (revisado por el equipo el 2026-12-19). Propuesto por Aplicación el 2026-12-17. **Los valores de las protecciones (plazos, reintentos, circuito, límites y consumidor) siguen siendo los iniciales:** la venta flash en GCP los puso a prueba (el bulkhead del monolito hacia Inventario rechazó órdenes y el circuito no se abrió), pero no se ajustaron con esa medición (ver Seguimiento).
- **Fecha:** 2026-12-17
- **Relacionado:** [ADR-003](ADR-003-saga-orquestada.md), [ADR-005](ADR-005-idempotencia-de-consumidores.md), [ADR-007](ADR-007-servicios-extraidos-y-lenguajes.md), [ADR-011](ADR-011-fachada-envoy-por-metodo.md), [saga.md](../contratos/saga.md) secciones 4, 6, 7 y 14, [inventario.md](../contratos/inventario.md) sección 13. Diagrama: [secuencia-saga-fallos.drawio](../diagramas/fase2/secuencia-saga-fallos.drawio) ([imagen](../diagramas/fase2/secuencia-saga-fallos.png)).

## Contexto

Al sacar Inventario y Pagos ([ADR-007](ADR-007-servicios-extraidos-y-lenguajes.md)), las llamadas de Órdenes pasan por la red y aparece la falla parcial: una llamada puede tardar, fallar o no decir si ocurrió. El caso más delicado es el timeout de `CobrarOrden`, porque no se sabe si el cobro se hizo. Hace falta acotar cuánto espera cada capa, decidir qué se reintenta y cortar rápido cuando un servicio está caído o saturado.

El objetivo de latencia (por ejemplo el p95 de `ReservarAsiento`) no se fija aquí. Lo debe fijar otro ADR, que todavía no existe. Este ADR solo guarda los valores iniciales de las protecciones.

## Factores de decisión

1. **Reintentar solo lo seguro.** Una operación se repite únicamente si repetirla no cambia el resultado, y nunca si el servicio respondió que está saturado.
2. **Un timeout no es un rechazo.** Si `CobrarOrden` no responde, se consulta el pago antes de decidir ([pagos.md](../contratos/pagos.md) sección 5).
3. **Que Pagos lento no afecte a Inventario.** Cada servicio tiene su propio circuito y su propio límite ([ADR-007](ADR-007-servicios-extraidos-y-lenguajes.md)).
4. **Cada capa espera menos que la de arriba:** el peor caso de una llamada interna tiene que caber en el plazo de la ruta que la origina.
5. **Rechazar pronto antes que hacer cola.** Una cola larga solo esconde la saturación.

## Alternativas consideradas

### Dónde se protege

| Alternativa | A favor | En contra |
|---|---|---|
| Solo en la fachada | Un solo lugar | La fachada no sabe qué operaciones son idempotentes y no ve las llamadas entre servicios |
| Solo en el cliente de cada llamada | Cada cliente conoce su operación | No frena la entrada y un servicio saturado recibe todo lo que llegue |
| **En las dos, cada una con lo suyo** | La fachada y los puertos limitan la entrada; el cliente reintenta y corta el circuito | Hay más valores que ajustar y que vigilar juntos |

### Reintentos

| Alternativa | A favor | En contra |
|---|---|---|
| Ninguno | Simple | Una falla corta tumba la llamada y la Saga espera a la pasada siguiente |
| **Pocos, con espera creciente y variación, solo si no hubo respuesta** | Tapan fallas cortas sin multiplicar la carga | Suman tiempo al peor caso |
| Muchos o sin límite | Casi no fallan | Con el servicio saturado, los reintentos lo hunden más |

### Qué hacer con el exceso de carga

| Alternativa | A favor | En contra |
|---|---|---|
| Hacer cola | No se rechaza a nadie | La cola crece, las esperas también y los plazos vencen igual |
| **Rechazar sin esperar con `RESOURCE_EXHAUSTED`** | La falla es inmediata y el cliente decide | Se rechaza antes de agotar la capacidad real, que no se midió |

Para el consumidor de Kafka se pensó en `pause()` y `resume()`. Se descartó: no hay cola que vaciar, porque el consumidor atiende un evento a la vez. Lo que podía pasar era tardar demasiado entre dos `poll`, y eso lo resuelve el presupuesto (ver abajo).

## Decisión

Proteger las llamadas **en las dos capas**, con pocos reintentos, y rechazar el exceso sin esperar. Todos los valores son los que ya están en el código y la configuración. La columna "Medido" dice si hay una medición detrás.

### Fachada (Envoy)

Los valores son de Plataforma ([ADR-011](ADR-011-fachada-envoy-por-metodo.md)); se listan aquí para ver cómo se apilan.

| Valor | Cuánto | Origen | Medido |
|---|---|---|---|
| Plazo por ruta | 5 s (salud: 2 s) | `charts/fachada/values.yaml`, `rutas.*.plazo` | Sin medir |
| Conexión a un backend | 1 s | `charts/fachada/templates/_envoy.tpl`, `connect_timeout` | Sin medir |
| Reintentos de la fachada | ninguno | ADR-011 | No aplica |
| Llamadas en curso y pendientes por destino | 512 y 256; el exceso se rechaza con `UNAVAILABLE` | `values.yaml`, `limites` | Sin medir |
| Conexiones por destino y entrantes | 1024 y 10 000 | `values.yaml`, `limites` | Sin medir |
| Expulsión de un pod | 5 errores 5xx seguidos, 15 s, hasta 50 % de los pods | `values.yaml`, `deteccionAtipicos` | Sin medir |

### Monolito hacia Inventario y hacia Pagos

| Valor | Cuánto | Origen (`monolito/src/main/resources/application.yml`) | Medido |
|---|---|---|---|
| Plazo de `ObtenerReservaVigente` / `ConfirmarReserva` / `LiberarReserva` | 1 s / 2 s / 2 s | `ticketera.inventario.grpc.plazo-*` | Sin medir |
| Plazo de `CobrarOrden` / `RevertirPago` / `ConsultarPago` | 2 s / 2 s / 1 s | `ticketera.pagos.grpc.plazo-*` | Sin medir |
| Intentos en total | 2 | `ticketera.resiliencia.{pagos,inventario}.intentos-maximos` | Sin medir |
| Espera entre intentos | 200 ms, factor 2.0 y variación (*jitter*) de 0.5, es decir entre 100 y 300 ms | `espera-inicial`, `multiplicador`, `jitter` | Sin medir |
| Circuit breaker, cuándo se abre | ventana de 20 llamadas, con un mínimo de 10; 50 % de fallas o 50 % de llamadas lentas (más de 1 s) | `ventana`, `minimo-llamadas`, `umbral-fallas`, `umbral-lentas`, `llamada-lenta` | Sin medir |
| Circuit breaker, cuándo vuelve | abierto 10 s y después prueba con 3 llamadas | `espera-abierto`, `llamadas-prueba` | Sin medir |
| Bulkhead | 10 llamadas simultáneas por servicio y por réplica, sin espera | `concurrentes`, `espera-bulkhead` (0 ms) | Sin medir |
| Peor caso de una llamada a Pagos con reintento | 6.3 s para `CobrarOrden` y `RevertirPago`: 2 intentos, cada uno con su plazo de 2 s más 1 s de `ConsultarPago` (2 × 3 s = 6 s), y hasta 300 ms de espera entre los dos intentos (200 ms con variación de 0.5) | [saga.md](../contratos/saga.md) sección 14 | Es una cuenta, no una medición |

Los valores de Pagos y de Inventario son los mismos, pero se configuran por separado. [pagos.md](../contratos/pagos.md) sección 6 todavía muestra la propuesta inicial (3 intentos y 100 ms): manda `application.yml`.

**Qué se reintenta y qué no.**

- Se reintenta **solo la falta de respuesta** (`UNAVAILABLE`, `DEADLINE_EXCEEDED`, `CANCELLED`) y solo en operaciones que se pueden repetir: `ObtenerReservaVigente` (es una lectura), `ConfirmarReserva`, `LiberarReserva`, `RevertirPago` y `CobrarOrden`, que es única por `orden_id`. En Pagos cuenta también `INTERNAL` y `UNKNOWN` cuando `ConsultarPago` no encuentra el pago.
- **`RESOURCE_EXHAUSTED` no se reintenta:** significa que el servicio ya está saturado, y repetir lo empeora. Se trata como "sin respuesta".
- Tampoco se reintenta un resultado de negocio (`RESERVA_NO_VIGENTE`, `COBRO_DISTINTO`, una reversión sin pago aprobado) ni una llamada rechazada por el circuito abierto o por el bulkhead lleno.
- `ConsultarPago` no tiene reintentos propios: va dentro de la llamada protegida de `CobrarOrden`.
- Con el circuito de Pagos abierto, `pedirCobros` omite la pasada y las órdenes se quedan en `PENDIENTE_PAGO`. Al cerrarse, la Saga vuelve a pedir el cobro con el mismo `orden_id`.
- La fachada no reintenta. El cliente de la entrada pública puede reintentar `ReservarAsiento` con espera y el mismo `request_id`.

### Entrada de cada proceso

| Valor | Cuánto | Origen | Medido |
|---|---|---|---|
| Llamadas simultáneas del monolito, por réplica y puerto público | 64; el exceso se rechaza con `RESOURCE_EXHAUSTED` (`MONOLITO_SATURADO`) | `application.yml`, `ticketera.entrada.concurrentes` | Sin medir |
| Llamadas simultáneas de Inventario, por réplica | 64 en el puerto público y 64 en el interno | `servicios/inventario/.../application.yml`, `ticketera.inventario.limite.*.concurrentes` | Sin medir (son una propuesta) |
| Llamadas simultáneas de Pagos, por réplica | 64 | `servicios/pagos/internal/configuracion/configuracion.go`, `PAGOS_MAX_CONCURRENCIA` | Sin medir |
| Pool de PostgreSQL de Inventario | 10 conexiones, 1 s de espera, 2 s para iniciar sesión | `application.yml`, `hikari` | Sin medir |
| Pool de PostgreSQL de Pagos | 10 conexiones, 2 s para conectar | `configuracion.go` | Sin medir |
| Rendimiento de un pod de Pagos | a 100 cobros por segundo, p95 de 3 ms y unos 80m de CPU; saturado, unos 1400 por segundo | [pagos.md](../contratos/pagos.md) sección 10 | **Medido**, en local y con una réplica |

Los límites quedan apilados: 64 en el monolito, 10 hacia Inventario por réplica y 64 más 64 en Inventario. En el puerto interno de Inventario el límite debe ser mayor o igual a las réplicas máximas del monolito por 10 (con 6 réplicas, 60), y con 64 alcanza.

### Consumidor de la Saga

| Valor | Cuánto | Origen (`application.yml`, `ticketera.ordenes.saga.consumidor`) | Medido |
|---|---|---|---|
| Eventos por `poll` (`max.poll.records`) | 50 | `max-poll-registros` | Sin medir |
| Tiempo máximo entre dos `poll` (`max.poll.interval.ms`) | 5 min | `max-poll-intervalo` | Sin medir |
| Presupuesto de un lote | 60 s; al llegar se corta el lote y se vuelve a leer lo no atendido. No puede pasar de la mitad del intervalo | `presupuesto-poll`, validado al arrancar | Sin medir |
| Espera de cada `poll` y pausa tras una falla | 500 ms y 1 s | `ConsumidorDeLaSaga` | Sin medir |

El presupuesto existe por una cuenta: con 50 eventos seguidos y todas las llamadas agotando sus intentos, un lote tardaría unos 745 s, más que los 300 s que Kafka da entre dos `poll`. Esa cifra también es una cuenta con los plazos por defecto, no una medición.

## Consecuencias

- **Positivas:**
  - Un servicio saturado o caído no arrastra al otro: cada uno tiene su circuito y su bulkhead.
  - Con el circuito abierto no se hacen llamadas inútiles y la Saga espera sin perder órdenes.
  - Un lote lento ya no hace que Kafka dé por caído al consumidor.
  - Un timeout nunca se toma como rechazo, así que no se libera un asiento cuyo cobro sí ocurrió.
  - La llamada interna de `CrearOrden` (`ObtenerReservaVigente`, 2.3 s en el peor caso según la misma cuenta) cabe en los 5 s de su ruta.
- **Negativas y riesgos:**
  - Una llamada a Pagos puede tardar hasta 6.3 s en el peor caso, más que el plazo de 5 s de una ruta de la fachada. Por eso la Saga pide el cobro desde `pedirCobros`, que corre cada segundo, y no dentro de una llamada del comprador.
  - Los límites apilados pueden rechazar antes de lo esperado, y no se sabe cuál se llena primero.
  - Los dos puertos de Inventario comparten un pool de 10 conexiones y admiten hasta 64 más 64 llamadas dentro, mucho más que el pool.
  - El circuito vive en memoria y arranca cerrado: cada réplica nueva o reiniciada lo aprende desde cero.
  - Con valores sin medir, los umbrales pueden abrir el circuito por una racha corta de fallas o tardar en abrirlo.

## Seguimiento

- **Todos los valores están sin medir**, salvo el rendimiento de un pod de Pagos en local. Hay que medirlos con una prueba de carga y ajustarlos.
- Por probar: los límites con varias réplicas, el reparto del pool entre los dos puertos de Inventario, cómo cuenta Envoy un `RESOURCE_EXHAUSTED` del servicio para expulsar un pod, y si la reflexión de gRPC cuenta contra el límite del puerto público.
- Los charts de Inventario y del monolito todavía no declaran estas variables ni los límites (el de Pagos solo declara `PAGOS_MAX_CONCURRENCIA`): corren con los valores por defecto del código.
- El objetivo de latencia que debe cumplir todo esto lo fija el [ADR-012](ADR-012-objetivo-p95-reservar-asiento.md). En GCP no se cumplió (ver su "Resultado oficial").
