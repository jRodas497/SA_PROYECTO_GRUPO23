# Auditoría de Inventario

`auditoria_sobreventa.sql` revisa que ningún asiento haya quedado con dos dueños. Solo lee.

Los comandos se corren desde `fase2/`, contra la base de Inventario, con las variables `POSTGRES_*` puestas. La contraseña se toma de `PGPASSWORD` o la pide `psql`.

## Auditoría

```bash
psql -X -v ON_ERROR_STOP=1 -h "$POSTGRES_HOST" -p "$POSTGRES_PUERTO" -d "$POSTGRES_BASE" -U "$POSTGRES_USUARIO" \
     -f servicios/inventario/auditoria/auditoria_sobreventa.sql
```

Si todo está bien salen **cero filas**: `(0 rows)`.

Cuidado con el código de salida:

- **Sin `ON_ERROR_STOP=1`, `psql` termina con 0 aunque la consulta falle.**
- Con la opción, una falla termina distinto de 0, pero **encontrar problemas también termina con 0**. Hay que mirar las filas.

| `problema` | Qué encontró |
|---|---|
| `DOS_RESERVAS_VIVAS` | un asiento con más de una reserva activa o confirmada |
| `VENDIDO_SIN_CONFIRMADA` | asiento vendido sin una reserva confirmada de ese mismo asiento |
| `RESERVADO_SIN_ACTIVA` | asiento reservado sin una reserva activa de ese mismo asiento |
| `CONFIRMADA_SIN_VENDIDO` | reserva confirmada cuyo asiento no está vendido a ella |
| `ACTIVA_SIN_RESERVADO` | reserva activa cuyo asiento no está reservado para ella |
| `ORDEN_REPETIDA` | una orden en más de una reserva confirmada |

La auditoría no compara contra Catálogo, así que no nota si sobran asientos. Correrla en medio de una venta no se probó [CONFIRMAR].

## Resumen por evento

```bash
psql -X -v ON_ERROR_STOP=1 -h "$POSTGRES_HOST" -p "$POSTGRES_PUERTO" -d "$POSTGRES_BASE" -U "$POSTGRES_USUARIO" <<'SQL'
SELECT evento_id,
       count(*) FILTER (WHERE estado = 'VENDIDO') AS vendidos,
       count(*) FILTER (WHERE estado = 'RESERVADO') AS reservados,
       count(*) FILTER (WHERE estado = 'DISPONIBLE') AS disponibles,
       count(*) FILTER (WHERE estado = 'VENDIDO') || ' de ' || count(*) AS vendidos_de_capacidad
  FROM inventario.asientos_evento
 GROUP BY evento_id
 ORDER BY evento_id;
SQL
```

La capacidad es la cantidad de asientos que el evento tiene en Inventario. La de la final tiene que ser 1000.

Con una base de prueba sembrada, con la final llena y 200 ventas, sale así:

```text
              evento_id               | vendidos | reservados | disponibles | vendidos_de_capacidad
--------------------------------------+----------+------------+-------------+-----------------------
 1c23c8a2-4555-4afe-84c0-bfdba7d0b67f |        0 |          0 |          72 | 0 de 72
 28034012-fc1d-45dd-b034-1b324758f0dc |        0 |          0 |          72 | 0 de 72
 723300cc-f860-46f3-a9d1-5ea9b7984ad2 |        0 |          0 |          72 | 0 de 72
 96c49eac-1aa8-4494-b853-af2c516d5aad |      200 |        800 |           0 | 200 de 1000
(4 rows)
```

## Comparar con Órdenes

Cada reserva confirmada de Inventario tiene que ser una orden vendida de Órdenes, y al revés. Como están en bases distintas, se sacan las dos listas y se comparan.

**Solo tiene sentido sin compras en curso.** Una compra a medio camino puede tener el asiento vendido en Inventario y la orden todavía no, y saldría como diferencia sin serlo.

Las variables `INVENTARIO_*` apuntan a la base de Inventario y las `ORDENES_*` a la del monolito. Antes de comparar, esto tiene que dar 0:

```bash
psql -X -A -t -v ON_ERROR_STOP=1 -h "$ORDENES_HOST" -p "$ORDENES_PUERTO" -d "$ORDENES_BASE" -U "$ORDENES_USUARIO" \
     -c "SELECT count(*) FROM ordenes.ordenes WHERE estado IN ('PENDIENTE_PAGO', 'PAGO_APROBADO', 'CONFIRMANDO_ASIENTO', 'COMPENSANDO')"
```

Después:

```bash
psql -X -A -t -v ON_ERROR_STOP=1 -h "$INVENTARIO_HOST" -p "$INVENTARIO_PUERTO" -d "$INVENTARIO_BASE" -U "$INVENTARIO_USUARIO" \
     -o /tmp/vendido_inventario.txt \
     -c "SELECT orden_id, reserva_id, evento_id, asiento_id FROM inventario.reservas WHERE estado = 'CONFIRMADA' ORDER BY orden_id" &&
psql -X -A -t -v ON_ERROR_STOP=1 -h "$ORDENES_HOST" -p "$ORDENES_PUERTO" -d "$ORDENES_BASE" -U "$ORDENES_USUARIO" \
     -o /tmp/vendido_ordenes.txt \
     -c "SELECT orden_id, reserva_id, evento_id, asiento_id FROM ordenes.ordenes WHERE estado IN ('PENDIENTE_BOLETO', 'COMPLETADA') ORDER BY orden_id" &&
diff -u /tmp/vendido_inventario.txt /tmp/vendido_ordenes.txt
```

Si coinciden no sale nada y termina con 0. Si no, termina con 1: una línea que empieza con `-` está solo en Inventario y una con `+` solo en Órdenes. Si las dos bases usan contraseñas distintas, hay que poner `PGPASSWORD` delante de cada `psql` o usar `~/.pgpass`.
