# Venta flash

500 usuarios virtuales durante 2 minutos contra un evento de 1,000 asientos: reservan, crean la orden, pagan y reciben su boleto. Después se auditan las bases para demostrar que no hubo sobreventa. El objetivo de latencia y la mezcla de acciones están en el [ADR-012](../../docs/adr/ADR-012-objetivo-p95-reservar-asiento.md).

| Archivo | Qué hace |
|---|---|
| `ejecutar.sh` | la prueba completa, de la creación del evento al reporte |
| `venta_flash.k6.js` | el escenario de carga |
| `identidades.py` | crea los compradores en Keycloak y pide un token de cada uno |
| `crear_evento_*.sql` | un evento nuevo por corrida, en Catálogo y en Inventario |
| `muestrear.sh` | ventas y réplicas cada 5 s |
| `auditar.sh` | cuentas y auditorías de un evento; también sirve suelto |
| `reporte.py` | el veredicto y `reporte.md`; sus pruebas están en `test_reporte.py` |
| `entorno.sh` | cómo entrar a las bases y a Kafka en Compose o en el clúster |

## En el clúster

Requisitos: `kubectl` con acceso al clúster, Docker, Python 3, el tráfico ya cortado hacia Inventario y los 1,000 asientos de la Final sembrados. Conviene lanzarla desde una máquina que no sea nodo, en la misma red.

```bash
ENTORNO=cluster GRPC_DIRECCION=<IP del nodo>:30090 ORIGEN="VM aparte, misma red" pruebas/venta-flash/ejecutar.sh
```

Si Inventario o Pagos todavía usan la base del monolito, agregue `BASE_INVENTARIO=ticketera` o `BASE_PAGOS=ticketera`. Entre una corrida y otra hay que esperar unos 5 minutos, a que el HPA vuelva al mínimo; si no, el script se detiene.

## En Compose

```bash
pruebas/venta-flash/ejecutar.sh
```

Usa el `.env` de la fase. Sirve para probar el script y para comparar cambios: no hay HPA y la carga compite por la misma CPU.

## Qué deja

La evidencia queda en `docs/evidencias/venta-flash/<corrida>/`. Lo principal es `reporte.md`. Termina con 0 si todo pasa, con 1 si algo falla y con 2 si no se pudo ejecutar.

| Comprobación | Pasa si |
|---|---|
| Cero sobreventa | se vendió algo y no más de la capacidad; órdenes completadas, cobros y boletos son los mismos que asientos vendidos; ningún asiento tiene dos dueños; las auditorías no devuelven filas; no quedan compras a medias |
| Compras completas | cada reserva lograda terminó en boleto, y la prueba y la base cuentan los mismos vendidos |
| Objetivo de p95 | se cumplen los dos límites del ADR-012 |
| Carga sostenida | participaron los 500 usuarios, sin respuestas inválidas y con 1 % o menos de reservas sin respuesta válida |
| Escalado de Inventario | quedaron listas más réplicas que antes de abrir la venta |

Una respuesta inválida (token vencido, argumento mal formado) es un error de la prueba, no del sistema.

Solo se repiten la saturación y las fallas técnicas, siempre con la misma clave idempotente: hasta 3 intentos por llamada. Quien ya tiene un asiento insiste más al crear la orden, hasta 6 intentos (`INTENTOS_COMPRA`), porque el contrato le indica reintentar con la misma reserva cuando recibe `INVENTARIO_NO_DISPONIBLE`.

## Datos y credenciales

- Cada corrida crea su propio evento en el estadio de la Final y **no borra nada**. Las corridas anteriores se pueden volver a auditar: `EVENTO_ID=<uuid> pruebas/venta-flash/auditar.sh`.
- El evento se crea directo en las bases, así que solo se usa en un entorno de prueba.
- Los compradores `flash-001` a `flash-050` quedan en Keycloak y se reutilizan.
- Los tokens duran 5 minutos. Viven en una carpeta temporal que se borra al terminar y no pasan por argumentos ni por la evidencia.

## Junto con el drain de un worker

`pruebas/drain/drenar_worker.sh` recibe la carga como comando:

```bash
export ENTORNO=cluster GRPC_DIRECCION=<IP del nodo>:30090 ORIGEN="VM aparte, misma red"
CARGA_CMD=pruebas/venta-flash/ejecutar.sh pruebas/drain/drenar_worker.sh <worker>
```
