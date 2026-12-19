# ADR-007: Servicios que se extraen en la Fase 2 y sus lenguajes

- **Estado:** aceptado. Reemplaza al [ADR-004](ADR-004-extraccion-fase2.md).
- **Fecha:** 2026-12-15

## Contexto

En la Fase 1 el sistema es un monolito modular: un solo despliegue, un esquema de PostgreSQL por módulo y comunicación por puertos o por eventos. En la Fase 2 algunos módulos salen a servicios propios con su propia base, y el monolito sigue atendiendo el resto (Strangler Fig).

El [ADR-004](ADR-004-extraccion-fase2.md) había elegido Notificaciones e Inventario. Dejó Pagos adentro porque el cobro es simulado y anotó que Pagos con Inventario tendría más sentido con un proveedor real. El cobro sigue siendo simulado, pero cambió lo que hay que demostrar: el enunciado de la fase recomienda extraer Inventario y Pagos, pide que los dos servicios estén en lenguajes distintos y plantea pruebas de fallas sobre Pagos.

## Factores de decisión

1. **Carga de la venta flash.** `ReservarAsiento` es el camino caliente cuando se abre una venta. Con Inventario aparte, se puede escalar solo ese servicio con su propio HPA.
2. **Aislamiento de fallas.** Pagos es el servicio al que se le eliminan pods y se le agrega latencia. Necesita un circuit breaker y un bulkhead propios, para que sus problemas no detengan las reservas ni las consultas.
3. **Costo de extraer.** Cuántas llamadas en proceso hay que convertir en llamadas por red.
4. **Riesgo de consistencia.** Si al extraer el módulo se parte una transacción que hoy es local.
5. **Lenguajes.** Cuánto código y cuántas pruebas se pueden reutilizar en cada servicio.

## Alternativas consideradas

### Qué módulos sacar

| Alternativa | A favor | En contra |
|---|---|---|
| **A. Notificaciones e Inventario** (la del ADR-004) | Notificaciones es barato de sacar y sirve para probar el camino; Inventario resuelve la carga | El caso que pide circuit breaker y bulkhead queda dentro del monolito, sin red de por medio |
| **B. Pagos e Inventario** | Salen el camino caliente y el servicio sobre el que se prueban las fallas; es la pareja que recomienda el enunciado | La llamada a Pagos pasa a la red y aparece el timeout ambiguo: no se sabe si el cobro ocurrió |
| **C. Los cinco módulos** | Cada uno escala y se despliega por separado | Muchos despliegues y muchas fallas distribuidas sin un motivo para la mayoría |

### En qué lenguaje escribir cada servicio

| Alternativa | A favor | En contra |
|---|---|---|
| Los dos en Java | Se reutiliza casi todo | No cumple con usar lenguajes distintos |
| Inventario en Go y Pagos en Java | Pagos se movería casi sin cambios | Habría que volver a escribir la protección contra la sobreventa y sus pruebas, que es la parte más delicada |
| **Inventario en Java y Pagos en Go** | Inventario conserva su dominio, su SQL y sus pruebas; Pagos es un módulo pequeño y ya tiene contrato | El equipo mantiene dos lenguajes y en Pagos no se reutiliza código |

## Decisión

Extraer **Inventario** y **Pagos** (alternativa B).

| Servicio | Lenguaje | Ubicación | Base de datos |
|---|---|---|---|
| Inventario | Java 21, Spring Boot y Maven, igual que el monolito | `fase2/servicios/inventario/` | propia |
| Pagos | Go | `fase2/servicios/pagos/` | propia |
| Catálogo, Órdenes y Notificaciones | Java | `fase2/monolito/` y sus módulos | la del monolito |

Órdenes sigue siendo el orquestador de la Saga ([ADR-003](ADR-003-saga-orquestada.md)).

**Inventario se queda en Java** porque su garantía contra la sobreventa vive en el dominio, en el SQL y en las restricciones de la base ([ADR-002](ADR-002-estrategia-contra-sobreventa.md)), y no depende de transacciones con otros módulos. Al mantener el lenguaje, ese código y sus pruebas, incluida la de 200 solicitudes simultáneas por un mismo asiento, se llevan al servicio nuevo.

**Pagos va en Go** porque solo lo llama el orquestador, con pocas operaciones (cobrar, consultar y revertir) que ya están descritas en su [contrato](../contratos/pagos.md). El cobro es único por orden gracias a una restricción en la base, y esa regla es fácil de repetir en otro lenguaje.

**Notificaciones se queda en el monolito.** Es barato de extraer, pero no tiene una carga propia ni es el caso que hay que aislar.

## Consecuencias

- **Positivas:**
  - Inventario puede escalar durante una venta sin escalar todo el monolito.
  - El circuit breaker y el bulkhead de Pagos quedan separados de los de Inventario, así un Pagos lento no consume lo que se usa para reservar.
  - Se comprueba que los contratos gRPC y los eventos Avro sirven entre lenguajes distintos.
- **Negativas:**
  - Las llamadas de Órdenes a Inventario y a Pagos pasan por la red. Hacen falta plazos, reintentos solo en operaciones idempotentes y manejo de respuestas que no llegan.
  - En Pagos hay que volver a escribir en Go las reglas, la persistencia, la publicación de eventos y la observabilidad que hoy da el monolito.
  - Hay dos despliegues y dos bases más que operar, y los datos que ya existen se tienen que migrar.
  - Notificaciones sigue compartiendo proceso con Órdenes: un problema de memoria o de CPU en uno afecta al otro.

## Seguimiento

- El relay del outbox para más de un proceso se decide en el [ADR-008](ADR-008-relay-del-outbox-compartido.md).
- La extracción de Inventario y los cambios de la Saga se detallan en [inventario.md](../contratos/inventario.md) y [saga.md](../contratos/saga.md).
- La base de cada servicio y la migración de los datos se deciden en el [ADR-009](ADR-009-base-de-datos-por-servicio-y-migracion.md), y los plazos, reintentos y circuit breaker en el [ADR-014](ADR-014-plazos-reintentos-y-circuit-breaker.md).
- Por medir en el clúster: si `ReservarAsiento` es el cuello de botella de la venta, y con qué métrica y umbral escala el HPA.
