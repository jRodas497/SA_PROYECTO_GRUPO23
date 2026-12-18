# Ticketera de conciertos y eventos: documento técnico, Fase 1

Software Avanzado, USAC. Grupo 23. Variante de dominio: **estadio con asientos numerados**.

> **Documento en construcción** (2026-12-11). Las secciones marcadas como *Pendiente* dependen de trabajo que aún no está integrado.

## Índice

1. [Introducción](#1-introducción)
2. [Estado de la implementación](#2-estado-de-la-implementación)
3. [Contexto y contenedores (C4)](#3-contexto-y-contenedores-c4)
4. [Arquitectura hexagonal](#4-arquitectura-hexagonal)
5. [Secuencia de compra y compensación](#5-secuencia-de-compra-y-compensación)
6. [Eventos de dominio](#6-eventos-de-dominio)
7. [Observabilidad](#7-observabilidad)
8. [Decisiones de arquitectura (ADR)](#8-decisiones-de-arquitectura-adr)
9. [Pruebas y evidencia](#9-pruebas-y-evidencia)
10. [Troubleshooting](#10-troubleshooting)
11. [Conclusiones](#11-conclusiones)

## 1. Introducción

Una ticketera tiene que resolver que muchas personas pidan el mismo asiento en el mismo instante, que los pagos fallen y que un lugar nunca se venda dos veces. La Fase 1 la construye como un **monolito modular** en Java 21 con Spring Boot: un solo despliegue con cinco módulos (Catálogo, Inventario, Órdenes, Pagos y Notificaciones) separados con arquitectura hexagonal, que se comunican por puertos y por eventos de dominio publicados con el patrón Outbox.

## 2. Estado de la implementación

| Parte | Estado |
|---|---|
| Esqueleto, contratos `.proto`, infraestructura en Compose | En `develop` |
| Seguridad con Keycloak (JWT y roles) | En `develop` |
| Catálogo | En `develop` |
| Notificaciones, esquemas Avro, idempotencia, correlación, salud | En `develop` |
| Publicador (relay) de la Outbox a Kafka | En `develop` ([ADR-006](adr/ADR-006-publicacion-de-eventos-con-relay-unico.md)) |
| Monolito en Compose: Dockerfile multi-stage y healthcheck de `readiness` | En `develop` |
| Inventario, con su servicio gRPC y la expiración de reservas | En `develop` ([ADR-002](adr/ADR-002-estrategia-contra-sobreventa.md)) |
| Semilla de asientos del inventario | En `develop`: el monolito copia los asientos de Catálogo al inventario en cada arranque (`SemillaDeInventario`) |
| Órdenes (orquestador de la Saga) y Pagos con su pasarela simulada | En `develop` ([ADR-003](adr/ADR-003-saga-orquestada.md)) |

## 3. Contexto y contenedores (C4)

Fuente editable de todos los diagramas: [diagramas-arquitectura-ticketera.drawio](diagramas/diagramas-arquitectura-ticketera.drawio).

### Nivel 1: contexto

![Diagrama C4 de contexto](diagramas/C4-Contexto.png)

### Nivel 2: contenedores

![Diagrama C4 de contenedores](diagramas/C4-Contenedores.png)

Las líneas punteadas eran conexiones pendientes al dibujarlo. La publicación a Kafka y la serialización Avro ya funcionan con el publicador de la Outbox. El único consumidor es el orquestador de la Saga en Órdenes, que escucha `pago-aprobado`, `pago-rechazado` y `reserva-expirada` ([ADR-003](adr/ADR-003-saga-orquestada.md)).

### Componentes del monolito

![Diagrama C4 de componentes del monolito](diagramas/C4-Componentes.png)

## 4. Arquitectura hexagonal

Cada módulo tiene `dominio` (Java puro), `aplicacion` (casos de uso y puertos) y `adaptador` (infraestructura). Las pruebas de ArchUnit fallan si el dominio importa un framework, si la aplicación depende de un adaptador o si un módulo usa el adaptador de otro. Cada módulo tiene su esquema en PostgreSQL.

Ejemplo, el módulo Notificaciones:

![Arquitectura hexagonal del módulo Notificaciones](diagramas/Hexagonal-Notificaciones.png)

El de Catálogo está en [hexagonal-catalogo.drawio](diagramas/hexagonal-catalogo.drawio).

## 5. Secuencia de compra y compensación

El diagrama muestra los tres caminos de la compra. En el código, el cobro lo pide una tarea y su resultado llega por Kafka (`pago-aprobado` o `pago-rechazado`); la compensación revierte el pago y además libera la reserva. Los estados, los disparadores y la secuencia con Kafka están en el [ADR-003](adr/ADR-003-saga-orquestada.md).

![Secuencia de compra y compensación](diagramas/Secuencia-compra.png)

## 6. Eventos de dominio

Seis eventos en Avro, registrados en Schema Registry al levantar Compose. Productores, consumidores, campos y convenciones en el [catálogo de eventos](catalogo-eventos.md).

Cada evento se guarda en la Outbox del módulo en la misma transacción que el cambio de estado. Un publicador único de Plataforma las recorre todas, convierte cada fila a Avro y la envía a Kafka con los headers `x-correlation-id` y `eventId`; la marca como publicada solo cuando el broker confirma ([ADR-006](adr/ADR-006-publicacion-de-eventos-con-relay-unico.md)). Los consumidores deduplican con Redis y además aplican efectos idempotentes en PostgreSQL ([ADR-005](adr/ADR-005-idempotencia-de-consumidores.md)). El de la Saga es el grupo `ordenes-saga`, que da cada paso con un `UPDATE` condicionado ([ADR-003](adr/ADR-003-saga-orquestada.md)).

## 7. Observabilidad

- **Registros JSON**, una línea por evento. Cada llamada gRPC registra `modulo`, `operacion`, `resultado`, `duracionMs` y `correlationId`. No se registran metadata, cuerpos, tokens ni códigos QR.
- **Correlación:** el `x-correlation-id` llega en la metadata gRPC (o se genera), se devuelve en la respuesta, se guarda en la Outbox y viaja como header de Kafka. Solo se aceptan hasta 64 caracteres `A-Z a-z 0-9 _ : -`; cualquier otro valor se reemplaza.
- **Salud gRPC:** `liveness` (el proceso responde) y `readiness` (además PostgreSQL). Kafka, Redis y Keycloak quedan fuera a propósito.

Ejemplo real de la prueba de concurrencia: la llamada ganadora y la publicación de su evento comparten el `correlationId`, que también llegó como header al mensaje de Kafka ([evidencia](evidencias/concurrencia/rafaga-20261211T164524Z/kafka.txt)).

```json
{"@timestamp":"2026-12-11T16:45:42.306418483Z","@version":"1","message":"Llamada gRPC terminada","logger_name":"ticketera.plataforma.observabilidad.InterceptorDeCorrelacion","thread_name":"grpc-default-executor-34","level":"INFO","level_value":20000,"correlationId":"rafaga-20261211T164524Z-112","modulo":"inventario","operacion":"ticketera.v1.InventarioService/ReservarAsiento","resultado":"OK","duracionMs":2161}
{"@timestamp":"2026-12-11T16:45:46.027668052Z","@version":"1","message":"Evento publicado desde inventario.outbox en reserva-creada","logger_name":"ticketera.plataforma.outbox.PublicadorDeOutbox","thread_name":"publicador-outbox","level":"INFO","level_value":20000,"correlationId":"rafaga-20261211T164524Z-112","modulo":"inventario","operacion":"publicarEvento","resultado":"OK","tabla":"inventario.outbox","topico":"reserva-creada","clave":"b8be6005-3409-4752-9be6-bd528ba3e832","eventId":"111d40a4-3093-4e96-b1d0-a1d869710e20","particion":2,"offset":0,"duracionMs":2954}
```

## 8. Decisiones de arquitectura (ADR)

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

## 9. Pruebas y evidencia

| Prueba | Cómo se ejecuta | Resultado |
|---|---|---|
| Automáticas | `./mvnw verify` | 184 pasan en `develop` con los cambios de Operación; 245 con Inventario integrado ([salida](evidencias/pruebas-automaticas.txt)) |
| Eventos duplicados (Kafka, Redis, PostgreSQL reales) | `EventosDuplicadosTest` | Un solo boleto con duplicados, Redis vacío, Redis caído y 20 hilos |
| 200 solicitudes por un asiento | `pruebas/concurrencia/ejecutar.sh` | **Pasa** con Inventario integrado (2026-12-11): 1 éxito, 199 `FAILED_PRECONDITION`, 0 inesperadas, una reserva viva ([evidencia](evidencias/concurrencia/rafaga-20261211T164524Z/LEEME.md)). Repetirla cuando Inventario esté en `develop` |
| Compra de la reserva ganadora: una venta y un boleto | `pruebas/concurrencia/completar_compra.py <carpeta>` | **Sin ejecutar:** necesita Órdenes y Pagos |
| Flujo de compra con grpcurl | `pruebas/flujo/flujo_compra.py --con-expiracion` | Con Inventario integrado: 9 pasan (incluida la expiración a los 10 minutos), 0 fallan, 4 bloqueados por Órdenes, 2 omitidos por Pagos ([salida](evidencias/flujo/flujo-2026-12-11.txt)). **Falta compra, rechazo, pago tardío y cobro o boleto duplicado** |
| Kafka detenido | [guía, sección 1](troubleshooting.md#1-kafka-detenido) | Evento retenido en la Outbox y publicado una sola vez al volver ([evidencia](evidencias/troubleshooting/kafka-outbox.txt)) |

## 10. Troubleshooting

Detección, diagnóstico, recuperación y verificación de cada falla en la [guía de troubleshooting](troubleshooting.md).

## 11. Conclusiones

- Separar un esquema por módulo y comunicarlos solo por puertos permitió que cada bloque avanzara por separado: al juntar Inventario con `develop`, el único conflicto fue una fila de una tabla del README, y las 245 pruebas pasaron sin tocar código.
- Con un `UPDATE` condicional y un índice único parcial, 200 solicitudes simultáneas por el mismo asiento dejaron exactamente una reserva, sin que ningún error de infraestructura se contara como rechazo.
- La Outbox hizo que una caída de Kafka solo atrase los eventos: la reserva se creó con Kafka detenido y su evento se publicó una sola vez al volver, con la misma correlación.
- La protección contra duplicados y sobreventa tiene que vivir en PostgreSQL. Redis acelera el caso normal, pero las pruebas con Redis vacío y caído muestran que la corrección no depende de él.
- Definir qué cuenta para la salud evita reinicios inútiles: con Kafka o Redis detenidos las consultas siguen funcionando.
- *Pendiente:* conclusiones sobre la Saga y el flujo completo, cuando Órdenes y Pagos estén integrados.
