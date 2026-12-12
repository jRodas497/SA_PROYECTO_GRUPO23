# ADR-005: Idempotencia de los consumidores

- **Estado:** aceptado (revisado por el equipo el 2026-12-12). TTL acordados: 30 s para `EN_PROCESO` y 7 días para `PROCESADO`, configurables en `ticketera.idempotencia`.
- **Fecha:** 2026-12-10

## Contexto

Kafka entrega cada mensaje al menos una vez. El enunciado exige consumidores idempotentes con Redis, y en la calificación se vacía Redis.

## Alternativas

| Alternativa | A favor | En contra |
|---|---|---|
| Solo Redis (`SET NX` antes de procesar) | Simple y rápido | Si se vacía, se duplican efectos. Si el proceso muere después de marcar, el evento se pierde |
| Solo una tabla de eventos procesados en PostgreSQL | Durable y transaccional | No cumple el requisito de usar Redis; escritura extra por mensaje |
| **Redis como atajo + efectos idempotentes en PostgreSQL** | Rápido en el caso normal y correcto aunque Redis falle | Cada consumidor tiene que garantizar su efecto en la base |

## Decisión

La tercera. `ConsumidorIdempotente.procesar(consumidor, eventId, efecto)`:

1. `SET ticketera:idem:<consumidor>:<eventId> EN_PROCESO NX` con TTL de **30 s**.
2. Ejecuta el efecto. Si falla, suelta el reclamo para que se reintente.
3. Solo al terminar bien marca `PROCESADO` con TTL de **7 días**, la retención por defecto de Kafka.

| Situación | Qué pasa |
|---|---|
| Duplicado normal | Se descarta sin tocar la base |
| Otro hilo lo está procesando | `EventoEnProcesoException`: no se confirma el offset y se reintenta |
| El proceso muere a medias | El reclamo caduca en 30 s y la reentrega lo procesa |
| Redis vacío | El efecto se repite y la restricción de PostgreSQL lo convierte en nada |
| Redis caído | Se procesa igual (se registra `REDIS_NO_DISPONIBLE`) |

## Consecuencias

- Redis queda fuera del health check: su caída no marca el monolito como no disponible.
- Todo consumidor nuevo **tiene que** apoyarse en una restricción única o una transición condicional. Usar `ConsumidorIdempotente` no basta.
- Un efecto que tarde más de 30 s puede ejecutarse dos veces a la vez; la misma restricción lo cubre.

## Evidencia

`ConsumidorIdempotenteTest` (Redis real) y `EventosDuplicadosTest` (Kafka, Redis y PostgreSQL reales): ver [`../evidencias/pruebas-automaticas.txt`](../evidencias/pruebas-automaticas.txt).
