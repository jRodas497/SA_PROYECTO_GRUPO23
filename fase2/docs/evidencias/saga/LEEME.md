# Reinicio del monolito a mitad de la Saga, 2026-12-12

**Resultado: PASA.** En 3 corridas, el `SIGKILL` dejó una orden a la mitad de la Saga, con el asiento por confirmar o con el boleto por emitir. Al volver el monolito, la tarea `retomarDetenidas` la terminó desde el paso guardado y con la correlación de su compra. En todas las corridas, cada orden quedó `COMPLETADA` con un pago, una venta, un boleto y sus cuatro pasos, sin repetir ninguno. Es la evidencia que el [ADR-003](../../adr/ADR-003-saga-orquestada.md) tenía pendiente.

## Qué hace la prueba

[`pruebas/saga/reinicio_a_mitad.py`](../../../pruebas/saga/reinicio_a_mitad.py):

1. Reserva N asientos con `comprador1` y lanza las N `CrearOrden` a la vez, cada una con su reserva y su clave de idempotencia.
2. Consulta PostgreSQL cada 20 ms. Cuando la segunda orden de la corrida deja `PENDIENTE_PAGO`, manda `docker kill --signal KILL` al contenedor del monolito.
3. Con el monolito abajo, guarda cuántas órdenes hay en cada estado y cuáles quedaron en un paso intermedio.
4. Espera 20 s, ejecuta `docker start`, espera a que el contenedor esté sano y a que todas las órdenes de la corrida terminen.
5. Verifica en PostgreSQL:
   - una orden `COMPLETADA` por compra;
   - un pago `APROBADO` por orden;
   - una reserva `CONFIRMADA` y un asiento `VENDIDO` por orden;
   - un boleto por orden;
   - cuatro pasos por orden, sin repetir ninguno;
   - todos los pasos con la correlación de su orden.

   También guarda los pasos y los registros JSON de las órdenes que quedaron a la mitad.

Si el `SIGKILL` no alcanza ninguna orden a la mitad, la corrida es **no concluyente** (código 2), aunque las verificaciones pasen. La caída cae en un momento al azar: si llega entre dos órdenes, no deja ninguna en un paso intermedio.

## Corridas

Las horas son UTC. Solo hay 72 asientos, así que la pila de prueba se volvió a crear con `docker compose down -v` antes de la tercera corrida y antes de la cuarta.

| Corrida | Versión del script | Compras | Al caer el monolito | Resultado |
|---|---|---|---|---|
| [043340Z](reinicio-20261212T043340Z/) | primera: el disparo era la primera orden | 30 | 1 `COMPLETADA`, 29 `PENDIENTE_PAGO` | No concluyente. La Outbox de Pagos publica cada segundo y su primera tanda traía un solo evento: la caída llegó antes de la tanda siguiente. Por eso el disparo pasó a la segunda orden |
| [043458Z](reinicio-20261212T043458Z/) | disparo en la segunda orden | 30 | 7 `COMPLETADA`, **1 `PENDIENTE_BOLETO`**, 22 `PENDIENTE_PAGO` | **PASA** |
| [043735Z](reinicio-20261212T043735Z/) | la misma, sin `__pycache__` y con líneas más cortas | 30 | 6 `COMPLETADA`, 24 `PENDIENTE_PAGO` | No concluyente. Esta versión todavía no verificaba nada después del reinicio si la corrida no era concluyente |
| [043954Z](reinicio-20261212T043954Z/) | final | 20 | 3 `COMPLETADA`, **1 `CONFIRMANDO_ASIENTO`**, 16 `PENDIENTE_PAGO` | **PASA** |
| [044045Z](reinicio-20261212T044045Z/) | final | 20 | 7 `COMPLETADA`, 13 `PENDIENTE_PAGO` | No concluyente. Las 20 terminaron bien |
| [044134Z](reinicio-20261212T044134Z/) | final | 20 | 8 `COMPLETADA`, **1 `CONFIRMANDO_ASIENTO`**, 11 `PENDIENTE_PAGO` | **PASA** |

Todas usaron el commit `3591bfe`, con la pasarela en `APROBAR`. El script se sube en el mismo cambio que esta evidencia. Entre versiones solo cambiaron el disparo y el manejo de las corridas no concluyentes, no la forma de medir.

## Una corrida paso a paso (044134Z)

| Hora | Qué pasó |
|---|---|
| 04:41:35.424 | Salen las 20 `CrearOrden` |
| 04:41:36.570 | La orden `fc2d646b…` pasa a `PAGO_APROBADO`: el consumidor atiende su `pago-aprobado` |
| 04:41:36.572 | La orden pasa a `CONFIRMANDO_ASIENTO` |
| 04:41:36.853 | `SIGKILL` al monolito. Quedan 8 órdenes `COMPLETADA`, 1 en `CONFIRMANDO_ASIENTO` y 11 en `PENDIENTE_PAGO` |
| 04:41:57.559 | `docker start` |
| 04:42:07.793 | El contenedor está sano |
| 04:42:15.417 | `retomarDetenidas` confirma el asiento: `CONFIRMANDO_ASIENTO` a `PENDIENTE_BOLETO` (`ASIENTO_VENDIDO`) |
| 04:42:15.450 | La orden pasa a `COMPLETADA` (`BOLETO_EMITIDO`), con la misma correlación `8a3e30fc…` de su compra |
| 04:42:21.855 | Kafka vuelve a entregar el `pago-aprobado` de esa orden. La Saga la encuentra `COMPLETADA` y no da ningún paso |
| 04:42:22.524 | Las 20 órdenes están terminadas |

## Qué muestra

- **El paso se guarda antes de seguir.** Las órdenes cortadas quedaron en el último estado guardado (`CONFIRMANDO_ASIENTO` o `PENDIENTE_BOLETO`), nunca en un estado a medias.
- **`retomarDetenidas` termina lo que dejó la caída.** En las tres corridas que pasaron, lo hizo unos 39 s después del último paso de la orden:
  - 20 s de caída;
  - unos 3 s de arranque;
  - los 15 s que espera su primera pasada.

  Para entonces la orden ya llevaba más de los 30 s sin cambios que hacen falta para tomarla como detenida.
- **Sin la tarea, la orden habría esperado a Kafka.** El grupo `ordenes-saga` recibió sus particiones unos 45 s después del `SIGKILL` en las tres corridas. Eso coincide con `session.timeout.ms`, que el consumidor no cambia y vale 45 s por omisión: hasta entonces, el coordinador del grupo seguía esperando al consumidor muerto.
- **Repetir no duplica nada.** El evento que volvió a llegar encontró la orden `COMPLETADA` y no hizo nada: siguen siendo cuatro pasos, un pago y un boleto. Las órdenes que esperaban en `PENDIENTE_PAGO` se completaron con sus `pago-aprobado`, que estaban en Kafka sin offset confirmado.
- **La Outbox también se recupera.** Los `boleto-emitido` que quedaron sin publicar al caer el monolito se publicaron después del arranque. Por ejemplo, en 043458Z había 3 pendientes desde hacía 24 s.

## Lo que no prueba

- Hay una sola instancia del monolito: quien retoma es el mismo proceso al volver, no otro.
- Solo prueba compras aprobadas. Retomar una compensación detenida lo cubre la prueba unitaria `siFallaLaReversionLaOrdenSigueCompensandoHastaQueSeRepita`, no esta corrida.

## Cómo repetirla

```
cd fase1
docker compose up -d
pruebas/sembrar_asientos.sh
pruebas/saga/reinicio_a_mitad.py 20
```

Cada corrida usa N asientos. Con los 72 del evento alcanzan tres corridas de 20. `docker compose down -v` borra los datos de la pila de prueba y permite empezar de nuevo.

## Archivos de cada corrida

| Archivo | Contenido |
|---|---|
| `parametros.txt` | commit, comando, número de compras, cuándo se manda el `SIGKILL` y cuánto tiempo queda abajo el monolito |
| `antes_del_reinicio.txt` | hora del `SIGKILL`, estados de la corrida con el monolito abajo, órdenes en un paso intermedio, pagos y boletos en ese momento |
| `despues_del_reinicio.txt` | horas de arranque y de fin, verificaciones con el valor esperado y estados finales. No está en 043340Z ni en 043735Z |
| `pasos_de_las_detenidas.txt` | `ordenes.saga_pasos` de las órdenes que quedaron a la mitad. Solo en las corridas que pasan |
| `registros.txt` | registros JSON del monolito, desde el arranque, de esas órdenes, y el conteo de todos los registros por mensaje. Solo en las corridas que pasan |
| `resultado.txt` | veredicto |
