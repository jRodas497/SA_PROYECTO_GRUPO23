# Ticketera de conciertos y eventos: documento técnico, Fase 2

Software Avanzado, USAC. Grupo 23. Variante de dominio: **estadio con asientos numerados**.

> **Estado del documento** (2026-12-18). Las filas y secciones marcadas **Pendiente (Operación)** esperan las corridas oficiales en el clúster: el pipeline de Jenkins, la venta flash de 500 usuarios y el drain de un worker. Lo demás está hecho y tiene evidencia enlazada.

## Índice

1. [Introducción](#1-introducción)
2. [Estado de la Fase 2](#2-estado-de-la-fase-2)
3. [Arquitectura (C4)](#3-arquitectura-c4)
4. [Servicios extraídos y una base por servicio](#4-servicios-extraídos-y-una-base-por-servicio)
5. [Clúster y despliegue en GCP](#5-clúster-y-despliegue-en-gcp)
6. [Corte de datos con escritor único](#6-corte-de-datos-con-escritor-único)
7. [Resiliencia y Saga con fallos](#7-resiliencia-y-saga-con-fallos)
8. [Entrega continua con Jenkins](#8-entrega-continua-con-jenkins)
9. [Arquitectura hexagonal](#9-arquitectura-hexagonal)
10. [Secuencia de compra y compensación](#10-secuencia-de-compra-y-compensación)
11. [Eventos de dominio](#11-eventos-de-dominio)
12. [Observabilidad](#12-observabilidad)
13. [Decisiones de arquitectura (ADR)](#13-decisiones-de-arquitectura-adr)
14. [Pruebas y evidencia](#14-pruebas-y-evidencia)
15. [Troubleshooting y runbook](#15-troubleshooting-y-runbook)
16. [Conclusiones](#16-conclusiones)

## 1. Introducción

Una ticketera tiene que resolver que muchas personas pidan el mismo asiento en el mismo instante, que los pagos fallen y que un lugar nunca se venda dos veces. La [Fase 1](../../fase1/docs/README.md) la construyó como un **monolito modular** en Java 21 con Spring Boot: cinco módulos (Catálogo, Inventario, Órdenes, Pagos y Notificaciones) separados con arquitectura hexagonal, que se comunican por puertos y por eventos de dominio publicados con el patrón Outbox.

La Fase 2 aplica **Strangler Fig** sobre ese monolito. **Inventario** (Java) y **Pagos** (Go) salen como servicios con su propia base, sin detener la venta. Una fachada Envoy decide a dónde va cada método, así que los clientes siguen usando los mismos contratos `.proto`. Todo corre en un **clúster kubeadm de tres nodos en GCP**, instalado con Helm, con Kafka replicado, autoescalado, observabilidad con Prometheus y Grafana, y un pipeline de Jenkins que prueba, construye y despliega.

## 2. Estado de la Fase 2

| Entregable | Estado | Evidencia |
|---|---|---|
| Extracción de Inventario (Java 21) y Pagos (Go) | Hecho, corriendo en GCP | [ADR-007](adr/ADR-007-servicios-extraidos-y-lenguajes.md), [compra completa en GCP](evidencias/flujo/flujo-gcp-20261218T231434Z.txt) |
| Una base y un rol por servicio | Hecho | [ADR-009](adr/ADR-009-base-de-datos-por-servicio-y-migracion.md); los 16 accesos de rol a base en [plataforma](evidencias/plataforma/plataforma-20261218T035735Z.txt) |
| Corte de datos de Inventario y Pagos con escritor único | Hecho en GCP el 2026-12-18, incluido `revocar` | Sección 6 y la compra posterior al corte |
| Fachada Envoy con ruteo por método | Hecho | [ADR-011](adr/ADR-011-fachada-envoy-por-metodo.md) |
| Clúster kubeadm de 3 nodos en GCP | Hecho | [verificación del clúster](evidencias/plataforma/cluster-20261218T022510Z.txt), PASA |
| Plataforma: PostgreSQL, Redis, Kafka con réplica 3, Schema Registry, Keycloak | Hecho | [verificación de la plataforma](evidencias/plataforma/plataforma-20261218T035735Z.txt), PASA |
| HPA y PDB en todos los servicios, réplicas repartidas en los workers | Hecho | La misma verificación |
| Resiliencia: plazos, reintentos, circuit breaker y bulkhead | Hecho | [ADR-014](adr/ADR-014-plazos-reintentos-y-circuit-breaker.md), corridas 4 a 6 de la [línea base](evidencias/venta-flash/linea-base/LEEME.md) |
| Observabilidad: Prometheus, Grafana, dashboards de negocio y técnico | Hecho | [Capturas](#dashboards) de la sección 12 |
| Pipeline de Jenkins: pruebas, imagen por commit, despliegue con Helm, humo y rollback | Escrito y con permisos aplicados en el clúster | [ADR-013](adr/ADR-013-pipeline-de-entrega.md), [`Jenkinsfile`](../Jenkinsfile). **Pendiente (Operación):** instalar Jenkins y una corrida completa con evidencia |
| Venta flash de 500 usuarios contra 1,000 asientos | Línea base local hecha | **Pendiente (Operación):** corrida oficial en GCP contra el objetivo del [ADR-012](adr/ADR-012-objetivo-p95-reservar-asiento.md) |
| Drain de un worker con carga | Script listo ([`drenar_worker.sh`](../pruebas/drain/drenar_worker.sh)) | **Pendiente (Operación):** corrida en GCP |
| Diagramas de la Fase 2 | Hecho: contenedores, despliegue, Strangler Fig, Saga con fallos y pipeline | [diagramas/fase2](diagramas/fase2/README.md) |
| Runbook de fallas del clúster | Hecho | [runbook](runbook/README.md) |

## 3. Arquitectura (C4)

### Contenedores después de la extracción

La fachada recibe todo el gRPC externo y lo enruta por método. Cada servicio tiene su base y publica sus eventos por Outbox en Kafka, con esquemas Avro validados en Schema Registry. Solo el monolito llama a Pagos. Detalle en el [índice de diagramas](diagramas/fase2/README.md).

![C4 nivel 2 de la Fase 2](diagramas/fase2/c4-contenedores.png)

### Strangler Fig antes y después

![Strangler Fig antes y después de la extracción](diagramas/fase2/strangler-fig.png)

### Fase 1, como referencia

El contexto (nivel 1) no cambia. Los diagramas de la Fase 1 siguen en [diagramas/](diagramas/), con su fuente editable en [diagramas-arquitectura-ticketera.drawio](diagramas/diagramas-arquitectura-ticketera.drawio).

![Diagrama C4 de contexto](diagramas/C4-Contexto.png)

## 4. Servicios extraídos y una base por servicio

| Servicio | Lenguaje | Base y rol | Qué expone |
|---|---|---|---|
| Monolito | Java 21, Spring Boot | `ticketera` / `monolito` | Catálogo, Órdenes (orquestador de la Saga) y Notificaciones |
| Inventario | Java 21, Spring Boot | `inventario` / `inventario` | `ObtenerDisponibilidad` y `ReservarAsiento` (públicos, puerto 9090) y la API interna que usa el monolito (9091, solo desde el monolito) |
| Pagos | Go | `pagos` / `pagos` | `PagosService`, solo para el monolito; no se publica en la fachada |

**Por qué estos dos ([ADR-007](adr/ADR-007-servicios-extraidos-y-lenguajes.md)).** Inventario concentra la carga de la venta flash y su garantía contra la sobreventa vive en su dominio y en el SQL, así que se lleva tal cual, con sus pruebas, en el mismo lenguaje. Pagos es independiente y su contrato es pequeño, lo que permite escribirlo en Go.

**Datos ([ADR-009](adr/ADR-009-base-de-datos-por-servicio-y-migracion.md)).** Una instancia de PostgreSQL con una base y un rol exclusivos por dueño. A `PUBLIC` se le quita `CONNECT`, así que cada rol solo entra a su base. La verificación del clúster lo comprueba con los 16 pares de rol y base. El monolito llama a cada servicio por gRPC con `round_robin` sobre su Service headless, y elige con `TICKETERA_INVENTARIO_DESTINO` y `TICKETERA_PAGOS_DESTINO` si usa el módulo interno (`en-proceso`) o el servicio (`grpc`).

## 5. Clúster y despliegue en GCP

### Nodos

| Nodo | Máquina | Rol | Qué corre |
|---|---|---|---|
| `t23-control` | e2-standard-4, IP externa fija | Control y nodo de datos (`ticketera.io/datos=si`) | PostgreSQL, Redis, Prometheus, operador de Strimzi, un broker de Kafka |
| `t23-worker-1` | e2-standard-2 | Worker | Monolito, Inventario, Pagos, Keycloak, Schema Registry, fachada, Grafana, un broker de Kafka |
| `t23-worker-2` | e2-standard-2 | Worker | Lo mismo que el worker 1: cada servicio tiene réplicas en los dos |

Kubernetes 1.36.8 con kubeadm y containerd, Calico con VXLAN y almacenamiento `local-path`, sobre Ubuntu 24.04 en `us-central1-a`. Desde internet solo se abren SSH, la API (6443), la fachada (30090) y Keycloak (30180), y únicamente para las IP del equipo. Cada integrante entra con roles de IAM de mínimo privilegio y OS Login. Las razones de esta topología están en el [ADR-010](adr/ADR-010-topologia-del-cluster-y-servicios-con-estado.md).

![Despliegue en Kubernetes](diagramas/fase2/despliegue-kubernetes.png)

### Namespaces y charts

| Namespace | Contenido |
|---|---|
| `aplicacion` | Monolito, Inventario y Pagos, cada uno con su chart sobre la librería `ticketera-lib` (Deployment, Services, HPA, PDB, NetworkPolicy, ServiceMonitor y Jobs de migración) |
| `datos` | PostgreSQL y Redis como StatefulSets con volumen |
| `plataforma` | Kafka (Strimzi, KRaft, 3 nodos con rol doble), Schema Registry, Keycloak, la fachada Envoy y Jenkins |
| `observabilidad` | Prometheus, Grafana, kube-state-metrics y node-exporter |
| `ci` | Agentes de prueba de Jenkins, aislados |

Los nombres, puertos, Secrets y métricas que comparten todos están en los [acuerdos de infraestructura](acuerdos-infra.md). Ningún secreto va en Git: [`crear-secretos.sh`](../infra/secretos/crear-secretos.sh) los crea en el clúster desde un archivo local con permisos 600.

### Instalación y verificación

Con las VMs creadas, el clúster se arma con los scripts de [infra/kubeadm](../infra/kubeadm/README.md), y [`infra/instalar.sh`](../infra/instalar.sh) instala toda la plataforma en orden. Los servicios se instalan con `helm upgrade --install --set imagen.tag=<sha12>`, usando las imágenes de `ghcr.io/isaacloarca` etiquetadas con el commit. [`verificar-plataforma.sh`](../infra/verificar-plataforma.sh) comprueba lo instalado y guarda la evidencia.

Resultado del 2026-12-18 ([evidencia](evidencias/plataforma/plataforma-20261218T035735Z.txt)):

- PostgreSQL y Redis listos, con su volumen. Redis rechaza conexiones sin contraseña y tiene AOF.
- Kafka `Ready`, con 3 brokers en 3 nodos distintos y los 6 tópicos con réplica 3 y `min.insync.replicas=2`, sin particiones subreplicadas.
- Los 6 esquemas Avro registrados. Keycloak con 2 réplicas, y el emisor de los tokens coincide con el que validan los servicios.
- Fachada, monolito, Inventario y Pagos con al menos 2 réplicas listas, con HPA y PDB.
- Prometheus sin objetivos caídos, y con el lag de los grupos de consumidores de Kafka.

**Corrección durante el despliegue.** La primera verificación marcaba siempre una falla en el lag de Kafka. La imagen de Prometheus no trae `wget`, y el script consultaba Prometheus con `wget` dentro del contenedor, así que la consulta fallaba sin avisar. Ahora consulta por el proxy de Services del API server y además comprueba que Prometheus responda ([evidencia de la falla](evidencias/plataforma/plataforma-20261218T034613Z.txt)).

## 6. Corte de datos con escritor único

Cada corte pasa los datos de un esquema del monolito a la base del servicio sin vender dos veces un asiento ni cobrar dos veces una orden. **En todo momento hay un solo escritor.** Los dos procedimientos están escritos paso a paso, con su vuelta atrás.

| | Inventario | Pagos |
|---|---|---|
| Procedimiento | [infra/datos/postgres/corte](../infra/datos/postgres/corte/README.md), 12 pasos | [servicios/pagos/corte](../servicios/pagos/corte/README.md), 8 pasos |
| Qué se pausa | `ReservarAsiento`, en la fachada (destino `rechazar`, que responde `UNAVAILABLE` con un mensaje que pide reintentar) | Solo los cobros. La Saga vuelve a pedir el cobro cada segundo, así que la venta no se detiene |
| Cómo se congela el origen | Un disparador que impide escribir en el esquema viejo, y espera a que se vacíe la Outbox | Un disparador que espera a los cobros en curso e impide escribir en `pagos.pagos` |
| Cómo se comprueba | `equivalencia.sql` en el origen y en el destino, y `diff` igual | Lo mismo, con una huella `md5` por tabla |
| Cambio de escritor | El monolito pasa a `grpc` y la fachada envía los dos métodos públicos al servicio | El monolito pasa a `grpc` |
| Cierre | `corte.sh revocar`: el rol del monolito pierde el acceso al esquema viejo | Lo mismo |

Los dos cortes se hicieron en el clúster de GCP el 2026-12-18 con la imagen `541992ea99fc`, incluido el `revocar`. Después, una compra completa por la fachada ([evidencia](evidencias/flujo/flujo-gcp-20261218T231434Z.txt)) pasó por Inventario, el monolito, Pagos y Kafka con `FALLA=0`. Las consultas al PostgreSQL del clúster que van al final de esa evidencia muestran 1 boleto, 1 `BoletoEmitido` y 1 pago para la orden, y 0 órdenes con más de un pago. Como el monolito ya no tenía acceso a los esquemas viejos, esa compra prueba también que no depende de ellos.

El corte de Pagos se ensayó antes en un clúster local con 5,000 pagos: pausar, copiar y comparar tardó 0.6 s ([README del corte](../servicios/pagos/corte/README.md#qué-se-ha-comprobado)). La duración de la ventana del corte de Inventario en GCP no se midió.

## 7. Resiliencia y Saga con fallos

La protección está en dos capas ([ADR-014](adr/ADR-014-plazos-reintentos-y-circuit-breaker.md)):

- **La fachada** pone un plazo por ruta, no reintenta y rechaza al instante lo que excede 512 llamadas en curso y 256 pendientes por destino.
- **El monolito** pone un plazo y pocos reintentos a cada llamada saliente, solo cuando la operación es idempotente, más circuit breaker y bulkhead hacia Inventario y Pagos, y un límite de entrada.

Lo que se rechaza por saturación responde `UNAVAILABLE`, y el cliente puede repetirlo con la misma clave de idempotencia sin duplicar nada.

La Saga sigue orquestada desde Órdenes ([ADR-003](adr/ADR-003-saga-orquestada.md)). El diagrama muestra el pago rechazado y el timeout con y sin cobro, con su compensación. Los casos están en el [contrato de la Saga](contratos/saga.md).

![Secuencia de la Saga con pago fallido y timeout](diagramas/fase2/secuencia-saga-fallos.png)

En la [línea base local](evidencias/venta-flash/linea-base/LEEME.md), una réplica de Inventario muerta con `kill -9` en plena venta solo hizo fallar 5 llamadas, que se repitieron sin duplicar nada. Con Pagos por gRPC, el bulkhead rechazó ráfagas y los reintentos del comprador vendieron los 1,000 asientos.

## 8. Entrega continua con Jenkins

![Pipeline de Jenkins](diagramas/fase2/pipeline-jenkins.png)

Jenkins corre dentro del clúster ([ADR-013](adr/ADR-013-pipeline-de-entrega.md)). Cada build hace lo siguiente:

1. Calcula la etiqueta, que es el SHA corto del commit.
2. Corre en paralelo las pruebas de Java, las de Go y la revisión de los charts, en un pod del namespace `ci` con Docker adentro (las pruebas usan Testcontainers).
3. Construye las tres imágenes y, en `develop` y `main`, las publica.
4. En `develop`, despliega con Helm desde un pod sin privilegios de `plataforma`: Pagos, Inventario, el monolito y la fachada, conservando los valores de los cortes. Después hace una prueba de humo por la fachada.
5. Si un release no queda listo o falla el humo, [`desplegar.sh volver`](../infra/jenkins/desplegar.sh) devuelve los cuatro a su revisión anterior.

El RBAC del despliegue ya está aplicado en el clúster de GCP.

**Pendiente (Operación):** instalar Jenkins con [`infra/jenkins/instalar.sh`](../infra/jenkins/README.md) y guardar la evidencia de una corrida completa en `develop` y de una vuelta atrás.

## 9. Arquitectura hexagonal

Cada módulo tiene `dominio` (Java puro), `aplicacion` (casos de uso y puertos) y `adaptador` (infraestructura). Las pruebas de ArchUnit fallan si el dominio importa un framework, si la aplicación depende de un adaptador o si un módulo usa el adaptador de otro. Cada módulo tiene su esquema en PostgreSQL. Esta separación es la que permitió extraer Inventario y Pagos cambiando solo el adaptador que los llama.

Ejemplo, el módulo Notificaciones:

![Arquitectura hexagonal del módulo Notificaciones](diagramas/Hexagonal-Notificaciones.png)

El de Catálogo está en [hexagonal-catalogo.drawio](diagramas/hexagonal-catalogo.drawio), y los componentes del monolito de la Fase 1 en [C4-Componentes.png](diagramas/C4-Componentes.png).

## 10. Secuencia de compra y compensación

El diagrama muestra los tres caminos de la compra. En el código, el cobro lo pide una tarea y su resultado llega por Kafka (`pago-aprobado` o `pago-rechazado`); la compensación revierte el pago y además libera la reserva. Los estados, los disparadores y la secuencia con Kafka están en el [ADR-003](adr/ADR-003-saga-orquestada.md). En la Fase 2 el cobro lo hace el servicio de Pagos por gRPC.

![Secuencia de compra y compensación](diagramas/Secuencia-compra.png)

## 11. Eventos de dominio

Seis eventos en Avro, registrados en Schema Registry; en el clúster los registra un Job al instalar la plataforma. Productores, consumidores, campos y convenciones están en el [catálogo de eventos](catalogo-eventos.md).

Cada evento se guarda en la Outbox de su dueño en la misma transacción que el cambio de estado. Un publicador lo convierte a Avro y lo envía a Kafka con los headers `x-correlation-id` y `eventId`, y lo marca como publicado solo cuando el broker confirma ([ADR-006](adr/ADR-006-publicacion-de-eventos-con-relay-unico.md), [ADR-008](adr/ADR-008-relay-del-outbox-compartido.md)). Los consumidores deduplican con Redis y además aplican efectos idempotentes en PostgreSQL ([ADR-005](adr/ADR-005-idempotencia-de-consumidores.md)). El de la Saga es el grupo `ordenes-saga`, que da cada paso con un `UPDATE` condicionado ([ADR-003](adr/ADR-003-saga-orquestada.md)).

## 12. Observabilidad

- **Registros JSON**, una línea por evento. Cada llamada gRPC registra `modulo`, `operacion`, `resultado`, `duracionMs` y `correlationId`. No se registran metadata, cuerpos, tokens ni códigos QR.
- **Correlación:** el `x-correlation-id` llega en la metadata gRPC (o se genera), se devuelve en la respuesta, se guarda en la Outbox y viaja como header de Kafka. Solo se aceptan hasta 64 caracteres `A-Z a-z 0-9 _ : -`; cualquier otro valor se reemplaza.
- **Salud gRPC:** `liveness` (el proceso responde) y `readiness` (además PostgreSQL). Kafka, Redis y Keycloak quedan fuera a propósito. Kubernetes usa las dos sondas, y la fachada usa `readiness` para dejar de enviar llamadas a una réplica.
- **Métricas:** cada servicio expone Prometheus en el puerto 8081, y un ServiceMonitor por release las recoge cada 15 s. Las métricas acordadas son RED de gRPC con buckets iguales en Java y Go, contadores de negocio, resiliencia, réplicas, la fachada y el lag de Kafka ([acuerdos, sección 10](acuerdos-infra.md#10-métricas)).

Ejemplo real de la prueba de concurrencia: la llamada ganadora y la publicación de su evento comparten el `correlationId`, que también llegó como header al mensaje de Kafka ([evidencia](evidencias/concurrencia/rafaga-20261211T164524Z/kafka.txt)).

```json
{"@timestamp":"2026-12-11T16:45:42.306418483Z","@version":"1","message":"Llamada gRPC terminada","logger_name":"ticketera.plataforma.observabilidad.InterceptorDeCorrelacion","thread_name":"grpc-default-executor-34","level":"INFO","level_value":20000,"correlationId":"rafaga-20261211T164524Z-112","modulo":"inventario","operacion":"ticketera.v1.InventarioService/ReservarAsiento","resultado":"OK","duracionMs":2161}
{"@timestamp":"2026-12-11T16:45:46.027668052Z","@version":"1","message":"Evento publicado desde inventario.outbox en reserva-creada","logger_name":"ticketera.plataforma.outbox.PublicadorDeOutbox","thread_name":"publicador-outbox","level":"INFO","level_value":20000,"correlationId":"rafaga-20261211T164524Z-112","modulo":"inventario","operacion":"publicarEvento","resultado":"OK","tabla":"inventario.outbox","topico":"reserva-creada","clave":"b8be6005-3409-4752-9be6-bd528ba3e832","eventId":"111d40a4-3093-4e96-b1d0-a1d869710e20","particion":2,"offset":0,"duracionMs":2954}
```

### Dashboards

Los dashboards se cargan como ConfigMaps ([infra/observabilidad/dashboards](../infra/observabilidad/dashboards)). Las capturas son del clúster de GCP el 2026-12-18, con la compra de prueba posterior a los cortes.

**Negocio:** ventas y cobros por minuto, asientos vendidos en el rango, asientos disponibles y reservados por evento, pagos rechazados, reversiones y pagos tardíos.

![Dashboard de negocio](evidencias/grafana/negocio.png)

**Técnico:** llamadas por segundo, errores técnicos, p95 por método, porcentaje de `ReservarAsiento` bajo 250 ms, réplicas listas y pedidas por el HPA, lag de Kafka, circuit breaker, rechazos por saturación y Outbox sin publicar. En el lag, Strimzi publica `-1` en las particiones donde el grupo aún no confirmó un offset, y el panel lo lleva a 0 con `clamp_min`.

![Dashboard técnico](evidencias/grafana/tecnico.png)

**Pendiente (Operación):** capturas de los dos dashboards durante la venta flash oficial.

## 13. Decisiones de arquitectura (ADR)

| ADR | Tema | Responsable | Estado |
|---|---|---|---|
| [001](adr/ADR-001-estilo-de-arquitectura.md) | Estilo de arquitectura (monolito modular hexagonal) | Plataforma | Aceptado |
| [002](adr/ADR-002-estrategia-contra-sobreventa.md) | Estrategia contra la sobreventa (actualización condicional atómica más restricciones únicas) | Aplicación | Aceptado |
| [003](adr/ADR-003-saga-orquestada.md) | Tipo de Saga (orquestada desde Órdenes, con el estado de cada paso en PostgreSQL) | Aplicación | Aceptado |
| [004](adr/ADR-004-extraccion-fase2.md) | Módulos a extraer en la Fase 2 | Conjunta | Reemplazado por [007](adr/ADR-007-servicios-extraidos-y-lenguajes.md) |
| [005](adr/ADR-005-idempotencia-de-consumidores.md) | Idempotencia de los consumidores | Operación | Aceptado |
| [006](adr/ADR-006-publicacion-de-eventos-con-relay-unico.md) | Publicación de eventos con un publicador único sobre una Outbox por esquema | Plataforma | Aceptado |
| [007](adr/ADR-007-servicios-extraidos-y-lenguajes.md) | Servicios que se extraen en la Fase 2 y sus lenguajes | Aplicación | Aceptado |
| [008](adr/ADR-008-relay-del-outbox-compartido.md) | Relay del outbox compartido entre el monolito e Inventario | Aplicación | Aceptado |
| [009](adr/ADR-009-base-de-datos-por-servicio-y-migracion.md) | Una base de datos por servicio y migración de los datos | Aplicación | Propuesto |
| [010](adr/ADR-010-topologia-del-cluster-y-servicios-con-estado.md) | Topología del clúster y ubicación de los servicios con estado | Plataforma | Propuesto |
| [011](adr/ADR-011-fachada-envoy-por-metodo.md) | Fachada Strangler Fig con Envoy y ruteo por método | Plataforma | Propuesto |
| [012](adr/ADR-012-objetivo-p95-reservar-asiento.md) | Objetivo de p95 de `ReservarAsiento` en la venta flash | Operación | Propuesto |
| [013](adr/ADR-013-pipeline-de-entrega.md) | Pipeline de entrega con Jenkins en el clúster | Operación | Propuesto |
| [014](adr/ADR-014-plazos-reintentos-y-circuit-breaker.md) | Plazos, reintentos y circuit breaker, con backpressure | Aplicación | Propuesto |

Los que siguen en "Propuesto" pasan a "Aceptado" cuando el equipo los revisa, en el ADR y en esta tabla.

## 14. Pruebas y evidencia

### Fase 2, en el clúster de GCP

| Prueba | Cómo se ejecuta | Resultado |
|---|---|---|
| Verificación del clúster | `infra/kubeadm/verificar-cluster.sh` | **Pasa** (2026-12-18, [evidencia](evidencias/plataforma/cluster-20261218T022510Z.txt)) |
| Verificación de la plataforma | `infra/verificar-plataforma.sh` | **Pasa** (2026-12-18, [evidencia](evidencias/plataforma/plataforma-20261218T035735Z.txt)) |
| Compra completa por la fachada, después de los dos cortes | `GRPC_DIRECCION=<IP>:30090 pruebas/flujo/flujo_compra.py` | **Pasa**, con `PASA=10 FALLA=0`: salud, identidad, roles, correlación, reserva idempotente, compra con boleto y orden inexistente. "Sin duplicados" queda bloqueado en el script porque consulta Compose, pero se comprobó con SQL en el clúster: 1 boleto, 1 `BoletoEmitido`, 1 pago y 0 órdenes con más de un pago ([evidencia](evidencias/flujo/flujo-gcp-20261218T231434Z.txt)) |
| Venta flash: 500 usuarios, 2 minutos, 1,000 asientos | `ENTORNO=cluster pruebas/venta-flash/ejecutar.sh` | **Pendiente (Operación).** Objetivo del [ADR-012](adr/ADR-012-objetivo-p95-reservar-asiento.md): p95 menor que 250 ms en las respuestas válidas y menor que 1 s en las reservas logradas, con errores y rechazos por saturación por debajo del 1 % |
| Drain de un worker con carga | `CARGA_CMD=pruebas/venta-flash/ejecutar.sh pruebas/drain/drenar_worker.sh <worker>` | **Pendiente (Operación)** |
| Pipeline completo y vuelta atrás | Build de `develop` en Jenkins | **Pendiente (Operación)** |

### Fase 2, antes del clúster

| Prueba | Resultado |
|---|---|
| Venta flash en contenedores, 6 corridas | Línea base, no es la evidencia oficial: 0 asientos con dos dueños en todas, p95 de las válidas de 3 a 137 ms, y los 1,000 asientos vendidos en la corrida 6 con Pagos por gRPC ([resumen](evidencias/venta-flash/linea-base/LEEME.md)) |
| Ensayo del corte de Pagos con 5,000 pagos en kind | Pausar, copiar y comparar en 0.6 s ([README del corte](../servicios/pagos/corte/README.md#qué-se-ha-comprobado)) |
| Charts, fachada, bases y Secrets sin clúster | Scripts de `pruebas/plataforma/` ([infra/README.md](../infra/README.md#pruebas-sin-clúster)) |

### Fase 1, en Compose

| Prueba | Cómo se ejecuta | Resultado |
|---|---|---|
| Automáticas | `./mvnw verify` | 184 pasan en `develop` con los cambios de Operación; 245 con Inventario integrado ([salida](evidencias/pruebas-automaticas.txt)) |
| Eventos duplicados (Kafka, Redis, PostgreSQL reales) | `EventosDuplicadosTest` | Un solo boleto con duplicados, Redis vacío, Redis caído y 20 hilos |
| 200 solicitudes por un asiento | `pruebas/concurrencia/ejecutar.sh` | **Pasa** (2026-12-11): 1 éxito, 199 `FAILED_PRECONDITION`, 0 inesperadas, una reserva viva ([evidencia](evidencias/concurrencia/rafaga-20261211T164524Z/LEEME.md)) |
| Flujo de compra con grpcurl | `pruebas/flujo/flujo_compra.py --con-expiracion` | En la Fase 1, sin Órdenes ni Pagos: 9 pasan, incluida la expiración a los 10 minutos ([salida](evidencias/flujo/flujo-2026-12-11.txt)). La compra completa quedó cubierta en la Fase 2 |
| Kafka detenido | [guía, sección 1](troubleshooting.md#1-kafka-detenido) | Evento retenido en la Outbox y publicado una sola vez al volver ([evidencia](evidencias/troubleshooting/kafka-outbox.txt)) |

## 15. Troubleshooting y runbook

- **Clúster (Fase 2):** el [runbook](runbook/README.md) sigue el orden síntoma, diagnóstico, corrección y validación para las fallas que se anuncian para la calificación: pods de Pagos eliminados en plena venta, nodo drenado, Secret roto, sonda rota, broker de Kafka detenido, versión defectuosa desplegada con Helm, latencia agregada a un servicio, y PostgreSQL o el nodo de datos caído. Ninguna corrección borra datos, tópicos ni volúmenes.
- **Compose (Fase 1):** la [guía de troubleshooting](troubleshooting.md) cubre la detección, el diagnóstico, la recuperación y la verificación de cada falla.

## 16. Conclusiones

**De la Fase 2:**

- La arquitectura hexagonal pagó en la extracción: Inventario y Pagos salieron cambiando el adaptador que los llama, y el resto del monolito no se enteró. Los clientes siguieron con los mismos `.proto` gracias a la fachada.
- El corte con escritor único funcionó en el clúster real. Una pausa corta en la fachada o en los cobros, una copia comparada con `equivalencia.sql` y el `revocar` final permitieron cambiar de dueño los datos sin una sola venta o cobro duplicado, y la compra posterior lo confirma.
- Con una base y un rol por dueño, el aislamiento lo garantiza PostgreSQL y no la disciplina del código: la verificación comprueba que ningún rol entra a la base de otro.
- Kafka con réplica 3 y mínimo 2 en sincronía, un broker por nodo, tolera perder un nodo sin dejar de escribir, y la Outbox retiene los eventos si se pierden dos.
- Una verificación tiene que fallar cuando no puede medir. La comprobación del lag que siempre fallaba escondía que la consulta a Prometheus nunca se ejecutaba, y por la misma razón "ningún objetivo caído" no era un dato confiable. Por eso ahora se comprueba primero que Prometheus responda.
- *Pendiente (Operación):* conclusiones de la venta flash oficial (p95 contra el ADR-012 y escalado del HPA), del drain de un worker y de la primera corrida del pipeline.

**De la Fase 1** (siguen vigentes):

- Con un `UPDATE` condicional y un índice único parcial, 200 solicitudes simultáneas por el mismo asiento dejaron exactamente una reserva, sin que ningún error de infraestructura se contara como rechazo.
- La Outbox hizo que una caída de Kafka solo atrase los eventos: la reserva se creó con Kafka detenido y su evento se publicó una sola vez al volver, con la misma correlación.
- La protección contra duplicados y sobreventa tiene que vivir en PostgreSQL. Redis acelera el caso normal, pero las pruebas con Redis vacío y caído muestran que la corrección no depende de él.
- Definir qué cuenta para la salud evita reinicios inútiles: con Kafka o Redis detenidos las consultas siguen funcionando.
