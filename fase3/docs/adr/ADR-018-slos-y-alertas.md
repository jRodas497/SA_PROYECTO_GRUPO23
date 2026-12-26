# ADR-018: SLO de la compra y de ReservarAsiento, y estrategia de alertas

- **Estado:** propuesto por Operación. Las reglas pasan `promtool test` sin clúster. Falta medir en GCP cuánto tardan en llegar los correos.
- **Fecha:** 2026-12-24
- **Relacionado:** [ADR-012](../../../fase2/docs/adr/ADR-012-objetivo-p95-reservar-asiento.md) (p95 de `ReservarAsiento` en la venta flash), [ADR-022](ADR-022-umbral-del-detector.md) (umbral del detector), [ADR-017](ADR-017-topologia-y-alta-disponibilidad.md) (VM apagada), [runbook](../operacion-runbook.md), [reglas](../../infra/observabilidad/reglas).

## Contexto

La Fase 3 pide dos SLO con ventana de 24 horas, alertas que avisen cuando se gasta el presupuesto y avisos de las fallas de la calificación. Todo tiene que llegar por correo en pocos minutos, sin que una falla llene la bandeja.

Lo que se puede medir hoy, sin cambiar el código:

- **Todos los servicios gRPC** exportan `grpc_server_handled_total{grpc_service, grpc_method, grpc_code}` y el histograma `grpc_server_handling_seconds`. Los servicios Java usan los mismos nombres de código que Go (`Unavailable`, `DeadlineExceeded`…), así que una consulta sirve para todos. El ServiceMonitor del chart agrega `servicio` y `nodo`.
- **El histograma no tiene `grpc_code`.** Mide dentro del servidor, sin la red ni la fachada. Sus cortes son los mismos en Java y en Go, e incluyen 0,5 s.
- **El cobro no lo pide el comprador.** `CrearOrden` deja la orden en `PENDIENTE_PAGO` y una tarea programada del monolito llama a `CobrarOrden` cada segundo. Si Pagos falla, la compra no termina, pero el comprador no recibe un error gRPC.
- **Los contadores se crean con la primera llamada.** Prometheus no ve el paso de nada a 1, así que la primera falla de cada código y método no cuenta en `rate()`. Con tráfico real es despreciable.

## Decisión

### SLO 1: disponibilidad de la compra

| | |
|---|---|
| **Objetivo** | 99 % de las llamadas sin error del servidor, en 24 horas |
| **Métodos** | `InventarioService/ReservarAsiento`, `OrdenesService/CrearOrden`, `OrdenesService/ConsultarOrden` y `PagosService/CobrarOrden`, en el namespace `aplicacion` y en cualquier servicio que los atienda |
| **Denominador** | Todas las respuestas de esos métodos: `sum(rate(grpc_server_handled_total{…}[w]))` |
| **Numerador (malas)** | Las que terminan con `Unknown`, `Internal`, `Unavailable`, `DeadlineExceeded`, `DataLoss` o `ResourceExhausted` |
| **Presupuesto** | 1 % de las llamadas del día. Con 1000 compras de 4 llamadas, unas 40 llamadas malas |

- **Por qué esos métodos.** Son los pasos que hace falta completar para comprar: reservar, crear la orden, cobrarla y consultarla hasta tener el boleto. `ObtenerDisponibilidad` queda fuera: es mirar el mapa, se llama muchas veces por compra y diluiría los errores. `CobrarOrden` entra aunque sea interno. Sin él, una caída de Pagos no gastaría presupuesto.
- **Por qué esos códigos.** Son los mismos que usa el detector. Los códigos de negocio (`FailedPrecondition` con el asiento ocupado, `NotFound`, `InvalidArgument`, `Unauthenticated`…) son respuestas correctas a una petición que no se puede atender. `ResourceExhausted` cuenta: es un servicio que rechaza por estar saturado, y el comprador no puede comprar. `Canceled` no cuenta: el cliente desistió.

### SLO 2: latencia de ReservarAsiento

| | |
|---|---|
| **Objetivo** | 95 % de las llamadas a `ReservarAsiento` en menos de 0,5 s, en 24 horas |
| **Denominador** | `grpc_server_handling_seconds_count{grpc_service="ticketera.v1.InventarioService", grpc_method="ReservarAsiento"}` |
| **Numerador (buenas)** | El mismo histograma con `le="0.5"` |
| **Presupuesto** | 5 % de las reservas del día |

Cuentan todas las respuestas, con reserva lograda o rechazada, porque el histograma no separa por código. Es la población "respuestas válidas" del ADR-012. Medido en el servidor, como allí se advierte, no incluye la red ni la cola de la fachada. El ADR-012 mide en el cliente y solo durante la venta flash. Este SLO mira todo el día.

### Alertas de consumo del presupuesto

Las dos usan la misma forma, con dos ventanas: la larga dice que el problema es real y la corta dice que sigue pasando. Así se resuelven pronto cuando se corrige. El ritmo de consumo es la proporción de llamadas malas dividida entre el presupuesto (1 % o 5 %).

| Alerta | Ritmo | Ventanas | Sostenida | El presupuesto del día se acaba en | Gastado al avisar, como mínimo | Severidad |
|---|---|---|---|---|---|---|
| Consumo rápido | 12 veces | 5 min y 1 min | 1 min | 2 horas | 12 × 6 min / 1440 min = 5 % | crítica |
| Consumo lento | 2 veces | 30 min y 5 min | 2 min | 12 horas | 2 × 32 min / 1440 min = 4,4 % | advertencia |

Umbrales de proporción mala:

| SLO | Rápido (12 × presupuesto) | Lento (2 × presupuesto) |
|---|---|---|
| Compra (1 %) | 12 % | 2 % |
| ReservarAsiento (5 %) | 60 % | 10 % |

**Tiempo hasta el aviso.** Con una falla que empieza de golpe con una proporción `e`, la ventana de `W` minutos pasa el umbral `u` a los `W × u / e` minutos. Después se suma el tiempo sostenido:

| Caso | Cálculo | Previsto | `promtool` |
|---|---|---|---|
| Compra, rápido, cobro fallando (`e` ≈ 25 %) | 5 × 0,12 / 0,25 = 2,4 min, más 1 | 3,4 min | 3,5 min |
| Compra, lento, el mismo caso | 30 × 0,02 / 0,25 = 2,4 min, más 2 | 4,4 min | 3 min (*) |
| Compra, lento, 5 % de errores | 30 × 0,02 / 0,05 = 12 min, más 2 | 14 min | 13,75 min |
| Reserva, rápido, todas lentas | 5 × 0,6 / 1 = 3 min, más 1 | 4 min | 4 min |
| Reserva, lento, todas lentas | 30 × 0,1 / 1 = 3 min, más 2 | 5 min | 3,25 min (*) |

(*) En la prueba hay menos de 30 minutos de historia, y `rate()` calcula sobre lo que hay: la ventana larga se llena antes. En producción vale el previsto.

**Tráfico mínimo.** Una alerta de consumo pide además 15 llamadas en 5 minutos (rápido) o 18 en 30 minutos (lento). Sin eso, de noche, dos errores de tres llamadas despertarían a alguien.

### Las demás alertas

| Alerta | Condición | Sostenida | Por qué así |
|---|---|---|---|
| `ServicioCaido` | Ningún pod del servicio responde al scrape (`up`), o no hay ninguno (`absent`). `cliente-web` no expone métricas: su Deployment sin réplicas disponibles | 1 min | Una réplica caída no es una caída: hay dos, con antiafinidad |
| `KafkaLagAlto` | Más de 100 mensajes sin leer de un grupo en un tópico | 2 min | Un pico de la venta flash se lee en segundos. `kafka_consumergroup_lag` vale -1 en una partición sin offset confirmado: con `>= 0` se descarta, porque sumado restaría lag real |
| `AnomaliaDetectada` | Puntaje sobre el umbral, por `objetivo` | 30 s | La regla del ADR-022, con `max by (objetivo)` para que dos réplicas del detector no choquen en el `on (objetivo)` |
| `DetectorSinDatos` | Última consulta buena hace más de 60 s, o sin métrica | 1 min | La del ADR-022 |
| `NodoNoListo` | `kube_node_status_condition{condition="Ready",status="true"} == 0` | 1 min | Kubernetes ya espera unos 40 a 50 s antes de marcarlo |
| `CertificadoNoListo` | `certmanager_certificate_ready_status` en `False` o `Unknown` | 2 min | Una reemisión normal tarda unos 20 s y no debe avisar |

### Correo

- **Un solo receptor** por SMTP con STARTTLS (`smtp.gmail.com:587` si no se indica otro). Cuenta que envía, contraseña de aplicación y destinatarios son obligatorios y viven en `observabilidad.env`, fuera de Git. La contraseña va en el Secret `alertmanager-correo` y Alertmanager la lee con `auth_password_file`. Ninguna dirección queda escrita en el repo.
- **Solo las alertas de Ticketera** (etiqueta `equipo=ticketera`) mandan correo. Las del chart, como `Watchdog`, van a un receptor nulo.
- **Para no llenar la bandeja:** se agrupa por alerta y servicio, el primer correo sale a los 30 s, los cambios del grupo cada 5 minutos y la repetición cada 2 horas (crítica) o 12 (advertencia). El consumo rápido de un SLO calla al lento del mismo SLO. Al resolverse llega un correo con `[RESUELTA]`.
- **El correo dice** la alerta, el servicio, qué pasa, qué significa y qué sección del [runbook](../operacion-runbook.md) mirar.

## Alternativas

| Alternativa | Por qué no |
|---|---|
| Ventanas que recomienda Google para 30 días (1 h y 6 h) | Con 24 horas, la ventana de 6 horas es un cuarto del día: avisa cuando ya se gastó buena parte del presupuesto, y un ensayo tardaría horas |
| SLO de la compra solo con los métodos públicos | No ve una caída de Pagos: el comprador no recibe error, la orden queda esperando |
| Incluir `ObtenerDisponibilidad` y todas las consultas | Diez lecturas del mapa por compra esconden las fallas de reservar o cobrar |
| SLO por compra terminada (orden `COMPLETADA` o expirada) | No hay métrica de órdenes por estado: habría que cambiar el código del monolito |
| Latencia medida en la fachada (Envoy) | Incluye la red, pero Envoy mide por destino y no por método: separar `ReservarAsiento` pide configurar estadísticas por ruta en la fachada |
| Alertar con el p95 calculado | Un percentil de un histograma se interpola y no se puede sumar: el SLO cuenta llamadas bajo el corte de 0,5 s |
| Dos réplicas de Prometheus para sobrevivir a una VM apagada | Pasa de los 500m de CPU del stack |

## Consecuencias y límites

- **Si Pagos cae del todo,** el circuito del monolito se abre y deja de llamar a `CobrarOrden`. Las fallas se cuentan hasta que se abre, y después solo las pruebas del circuito. La alerta llega por el consumo rápido o por `ServicioCaido`, pero el SLO subestima cuántas compras quedaron sin cobrar.
- **Las llamadas que la fachada rechaza** (por ejemplo, un método en pausa durante un corte) no llegan al servidor y no gastan presupuesto.
- **Prometheus y Alertmanager tienen un solo pod con disco local.** Si se apaga el worker donde están, no hay alertas hasta que vuelve. El runbook dice cómo verlo antes del ensayo.
- **La ventana de 24 horas cabe** en los 3 días de retención de Prometheus.
- **Los umbrales y tiempos son de las pruebas de `promtool`,** no del clúster. El ensayo en GCP tiene que medir cuánto tarda el correo de cada alerta.
- **El detector** (ADR-022) complementa estas alertas: avisa de cambios que no alcanzan a gastar el presupuesto, como 250 ms de latencia en Pagos. Su regla queda aquí, sin cambiar el umbral.
