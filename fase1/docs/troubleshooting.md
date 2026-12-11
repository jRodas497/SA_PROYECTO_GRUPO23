# Guía de troubleshooting y recuperación

Comandos desde `fase1/`, con la infraestructura arriba y el `.env` cargado.

## Primero, siempre

```
docker compose ps -a
grpcurl -plaintext -import-path proto -proto health.proto -d '{"service":"readiness"}' 127.0.0.1:9090 grpc.health.v1.Health/Check
```

| Servicio de salud | Qué comprueba | Si falla |
|---|---|---|
| `liveness` | El proceso responde | Reiniciar el monolito |
| `readiness` | PostgreSQL responde | Revisar PostgreSQL; no hace falta reiniciar el monolito |

Kafka, Redis y Keycloak **no** cambian la salud: sin ellos la plataforma sigue atendiendo de forma degradada.

Los registros son JSON. Para seguir una petición, envía `-H 'x-correlation-id: diag-1'` y filtra:

```
grep '"correlationId":"diag-1"' registro-del-monolito.log
```

## Estado de la verificación

| Escenario | Qué se ejecutó contra el sistema real (2026-12-10) | Qué falta |
|---|---|---|
| Kafka detenido | Salud y consultas siguen; tópicos y esquemas se conservan | Outbox pendiente → publicada: necesita el relay y el flujo de compra |
| Kafka detenido con una Saga en curso | Nada | Todo: necesita Órdenes, Pagos y el relay |
| Redis vacío o caído | Salud y consultas siguen. Duplicados: cubierto por pruebas automáticas | Repetirlo con un consumidor del monolito en marcha |
| Keycloak cambiado | Completo: falla, diagnóstico, restauración | — |
| Ráfaga sobre un asiento | Ensayo con adaptador temporal | Repetir con el Inventario integrado |

---

## 1. Kafka detenido

**Detección.** `docker compose ps -a` muestra `kafka` como `Exited`. Con el publicador en marcha, crecen las filas pendientes:

```sql
SELECT 'inventario' AS modulo, count(*) FROM inventario.outbox WHERE publicado_en IS NULL
UNION ALL SELECT 'notificaciones', count(*) FROM notificaciones.outbox WHERE publicado_en IS NULL;
```

(Agrega `ordenes` y `pagos` cuando existan sus tablas.)

**Qué ocurre.** El cambio de estado y su evento se guardan en la misma transacción de PostgreSQL, así que no se pierde nada: los eventos esperan en la Outbox.

**Diagnóstico.** `docker compose logs --tail 50 kafka`; columnas `intentos` y `ultimo_error` de la Outbox.

**Recuperación.** `docker compose start kafka` y esperar `healthy`.

**Verificación.** La consulta de pendientes vuelve a 0; `docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list` muestra los seis tópicos. Si algún mensaje se publicó dos veces, los consumidores lo descartan por `eventId`.

**No hacer:** marcar filas como publicadas a mano.

Evidencia: [kafka.txt](evidencias/troubleshooting/kafka.txt).

### Con una Saga en curso

> Procedimiento **sin ejecutar**: Órdenes, Pagos y el relay todavía no existen.

1. `docker compose stop kafka`.
2. Reservar un asiento y llamar a `CrearOrden` con `-H 'x-correlation-id: saga-kafka-1'`. Anotar `orden_id`.
3. **Antes:** consultar la orden y contar las filas pendientes de las Outbox (consulta de arriba).
4. `docker compose start kafka` y esperar `healthy`.
5. **Después:** repetir las consultas.

**Esperado.** La Saga continúa desde el estado que dejó guardado, sin que el cliente repita la compra. Si la reserva sigue vigente, la orden termina `COMPLETADA`. Si venció durante la caída, termina `COMPENSADA`, sin boleto y con el asiento libre. Si el pago se rechazó, termina `RECHAZADA` y el asiento libre. En los tres casos las Outbox quedan sin pendientes.

**Sin duplicados** (debe devolver 0 filas):

```sql
SELECT orden_id, count(*) FROM notificaciones.boletos GROUP BY orden_id HAVING count(*) > 1;
SELECT payload->>'ordenId', count(*) FROM pagos.outbox WHERE tipo_evento = 'PagoAprobado' GROUP BY 1 HAVING count(*) > 1;
```

## 2. Redis vacío o detenido

**Detección.** `docker compose exec redis redis-cli dbsize` da 0, o `redis-cli ping` no responde. En los registros aparece `"resultado":"REDIS_NO_DISPONIBLE"`.

**Qué ocurre.** Se pierde el atajo de deduplicación, no la garantía: los efectos duplicados los frenan las restricciones de PostgreSQL. La sobreventa no depende de Redis.

**Recuperación.** `docker compose start redis`. No hay que reconstruir nada: las claves se vuelven a crear al consumir.

**Verificación.** Ningún asiento con dos boletos (debe devolver 0 filas):

```sql
SELECT evento_id, asiento_id, count(*) FROM notificaciones.boletos GROUP BY 1, 2 HAVING count(*) > 1;
```

Evidencia: [redis.txt](evidencias/troubleshooting/redis.txt) y `EventosDuplicadosTest`.

## 3. Configuración de Keycloak cambiada

**Detección.** Todas las llamadas responden `UNAUTHENTICATED` o `PERMISSION_DENIED`.

**Diagnóstico.** El registro dice la causa:

| En el registro | Causa probable | Cómo comprobar |
|---|---|---|
| `[AUDIENCIA]` | Cambió el mapper de audiencia | `./scripts/token_usuario.py comprador1` y mirar `aud` |
| `[EMISOR]` | Cambió el hostname o el realm | mirar `iss` |
| `[FIRMA]` | Se rotaron o retiraron llaves | mirar `kid`; `./scripts/simular_fallas.sh estado` |
| `[JWKS_INALCANZABLE]` | Keycloak caído o URL mala | `docker compose ps keycloak` |
| `Permiso denegado ... roles=[]` | Se quitó un rol | mirar `roles` del token |

**Recuperación.** Deshacer el cambio en la consola, o:

```
./scripts/simular_fallas.sh audiencia-restaurar
./scripts/simular_fallas.sh rol-restaurar comprador1
./scripts/simular_fallas.sh llave-restaurar
```

Después **pedir un token nuevo**: los emitidos antes no cambian.

**Verificación.** `ListarEventos` responde con un token nuevo.

**Cuidado.** El monolito guarda las llaves 5 minutos; un cambio de llaves puede tardar eso en notarse.

Evidencia: [keycloak.txt](evidencias/troubleshooting/keycloak.txt).

## 4. Ráfaga de compras sobre el mismo asiento

**Comando.**

```
./pruebas/concurrencia/ejecutar.sh
```

**Esperado.** 1 éxito, 199 `FAILED_PRECONDITION`, 0 respuestas inesperadas.

Después, antes de 10 minutos, completar la compra ganadora y comprobar que hay una sola venta y un solo boleto:

```
./pruebas/concurrencia/completar_compra.py docs/evidencias/concurrencia/<corrida>
```

**Diagnóstico si no.**

| Síntoma | Qué revisar |
|---|---|
| Más de un éxito | Sobreventa: revisar el `UPDATE ... WHERE estado = 'DISPONIBLE'` y el índice `una_reserva_viva_por_asiento` |
| `DEADLINE_EXCEEDED` o `UNAVAILABLE` | No es conflicto de negocio: pool de conexiones o PostgreSQL saturado |
| `UNAUTHENTICATED` | El token venció (dura 5 minutos) |
| 0 éxitos | El asiento ya estaba ocupado |

```sql
SELECT estado, count(*) FROM inventario.reservas WHERE asiento_id = '<asiento>' GROUP BY estado;
```

**Recuperación.** No hay que borrar nada: la reserva ganadora vence sola a los 10 minutos.

Evidencia: [ensayo-concurrencia/](evidencias/ensayo-concurrencia/LEEME.md).

## 5. PostgreSQL detenido

`readiness` pasa a `NOT_SERVING` y `liveness` sigue `SERVING`. `docker compose start postgres`; el monolito se reconecta solo.

Evidencia: [postgres.txt](evidencias/troubleshooting/postgres.txt).
