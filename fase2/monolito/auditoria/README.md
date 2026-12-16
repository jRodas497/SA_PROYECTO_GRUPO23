# Auditoría de Órdenes

`auditoria_ordenes.sql` revisa las órdenes vendidas, o sea las que están en `PENDIENTE_BOLETO` o `COMPLETADA`. Solo lee.

## Cómo se corre

Desde `fase2/`, contra la base del monolito, con las variables `POSTGRES_*` puestas. La contraseña se toma de `PGPASSWORD` o la pide `psql`.

El evento y su capacidad se pasan con dos `SET` antes del archivo, en el mismo `psql`. Este es el ejemplo para la Final del Campeonato:

```bash
psql -X -v ON_ERROR_STOP=1 -h "$POSTGRES_HOST" -p "$POSTGRES_PUERTO" -d "$POSTGRES_BASE" -U "$POSTGRES_USUARIO" \
     -c "SET auditoria.evento_id = '96c49eac-1aa8-4494-b853-af2c516d5aad'" \
     -c "SET auditoria.capacidad = '1000'" \
     -f monolito/auditoria/auditoria_ordenes.sql
```

| Evento | `auditoria.evento_id` | `auditoria.capacidad` |
|---|---|---|
| Final del Campeonato | `96c49eac-1aa8-4494-b853-af2c516d5aad` | 1000 |
| Concierto de Apertura | `28034012-fc1d-45dd-b034-1b324758f0dc` | 72 |
| Clásico Nacional | `723300cc-f860-46f3-a9d1-5ea9b7984ad2` | 72 |
| Festival de Verano | `1c23c8a2-4555-4afe-84c0-bfdba7d0b67f` | 72 |

Los dos parámetros son obligatorios. Si falta uno sale `unrecognized configuration parameter` y no hay resultado.

## Resultado esperado

Si todo está bien salen **cero filas**: `(0 rows)`.

Cuidado con el código de salida:

- **Sin `ON_ERROR_STOP=1`, `psql` termina con 0 aunque la consulta falle.**
- Con la opción, una falla termina distinto de 0, pero **encontrar problemas también termina con 0**. Hay que mirar las filas.

| `problema` | Qué encontró | Alcance |
|---|---|---|
| `SOBRE_CAPACIDAD` | más órdenes vendidas que la capacidad | el evento pedido |
| `DOS_ORDENES_VENDIDAS` | dos órdenes vendidas del mismo asiento | todos los eventos |
| `RESERVA_REPETIDA` | una reserva en más de una orden | todos |
| `COMPLETADA_SIN_BOLETO` | orden completada sin boleto | todos |

La capacidad la pone quien corre la auditoría, así que un número equivocado puede tapar el problema.

Para comparar las órdenes vendidas con lo que tiene Inventario, ver [la auditoría de Inventario](../../servicios/inventario/auditoria/README.md#comparar-con-órdenes).
