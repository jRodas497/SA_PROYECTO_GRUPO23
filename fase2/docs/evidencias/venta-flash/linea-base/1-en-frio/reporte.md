# Reporte de la venta flash `flash-20261217T032836Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 1000 vendidos de 1000, 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Objetivo de p95 | PASA | 4 ms en total y 422 ms en las logradas; objetivo: menos de 500 ms |
| Carga sostenida | PASA | 500 de 500 usuarios durante 120 s, 0.00% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | NO APLICA | el entorno no tiene HPA |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261217T032836Z |
| entorno | compose |
| commit | b7047fb05302 con cambios sin commit |
| carga | 500 usuarios virtuales, subida de 30 s, venta abierta 120 s |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | 7c331272-192f-4eee-ab42-3b5c46f97dd3, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 500 ms (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | la misma máquina que el entorno |
| conexión TCP desde el origen | 0.1 ms |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 47309 | 2 | 4 | 16 | 531 |
| — reservas logradas | 1000 | 6 | 422 | 514 | 531 |
| — asiento ya ocupado | 46309 | 2 | 3 | 7 | 530 |
| — fallidas (fuera del objetivo) | 0 | 0 | 0 | 0 | 0 |
| ObtenerDisponibilidad | 5752 | 9 | 14 | 90 | 474 |
| CrearOrden | 1000 | 7 | 549 | 658 | 858 |
| Compra completa, hasta el boleto | 1000 | 8194 | 10387 | 10860 | 10946 |

Con la venta abierta se atendieron 394 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 1000 |
| Rechazos por asiento ocupado | 46309 |
| Rechazos por saturación | 0 |
| Errores técnicos | 0 |
| Reintentos con la misma clave | 0 |
| Compras completadas | 1000 |
| Compras no completadas | 0 |

## Estado final en las bases de datos

| Dato | Valor |
| --- | --- |
| capacidad | 1000 |
| vendidos | 1000 |
| reservados | 0 |
| disponibles | 0 |
| reservas_creadas | 1000 |
| compradores_distintos | 50 |
| asientos_con_dos_duenos | 0 |
| ordenes_completadas | 1000 |
| ordenes_en_curso | 0 |
| boletos | 1000 |
| cobros_aprobados | 1000 |
| auditoria_inventario | 0 |
| auditoria_ordenes | 0 |
| diferencias_inventario_ordenes | 0 |

## Evolución

El segundo 0 es la apertura de la venta. Las réplicas son las de Inventario.

| Segundo | vendidos | reservados | ordenes_en_curso | outbox_pendiente | replicas_deseadas | replicas_listas | cpu_pct |
| --- | --- | --- | --- | --- | --- | --- | --- |
| -33 | 0 | 0 | 0 | 0 |  |  |  |
| -28 | 0 | 0 | 0 | 0 |  |  |  |
| -23 | 0 | 0 | 0 | 0 |  |  |  |
| -18 | 0 | 0 | 0 | 0 |  |  |  |
| -13 | 0 | 0 | 0 | 0 |  |  |  |
| -8 | 0 | 0 | 0 | 0 |  |  |  |
| -3 | 0 | 0 | 0 | 0 |  |  |  |
| 2 | 25 | 404 | 403 | 611 |  |  |  |
| 7 | 200 | 356 | 365 | 349 |  |  |  |
| 12 | 450 | 295 | 300 | 306 |  |  |  |
| 17 | 600 | 255 | 259 | 159 |  |  |  |
| 22 | 847 | 88 | 93 | 59 |  |  |  |
| 27 | 975 | 10 | 4 | 10 |  |  |  |
| 32 | 993 | 2 | 2 | 4 |  |  |  |
| 37 | 997 | 0 | 0 | 0 |  |  |  |
| 42 | 998 | 0 | 0 | 1 |  |  |  |
| 47 | 999 | 1 | 1 | 2 |  |  |  |
| 52 | 1000 | 0 | 0 | 0 |  |  |  |
| 57 | 1000 | 0 | 0 | 0 |  |  |  |
| 62 | 1000 | 0 | 0 | 0 |  |  |  |
| 67 | 1000 | 0 | 0 | 0 |  |  |  |
| 72 | 1000 | 0 | 0 | 0 |  |  |  |
| 77 | 1000 | 0 | 0 | 0 |  |  |  |
| 82 | 1000 | 0 | 0 | 0 |  |  |  |
| 87 | 1000 | 0 | 0 | 0 |  |  |  |
| 92 | 1000 | 0 | 0 | 0 |  |  |  |
| 97 | 1000 | 0 | 0 | 0 |  |  |  |
| 102 | 1000 | 0 | 0 | 0 |  |  |  |
| 107 | 1000 | 0 | 0 | 0 |  |  |  |
| 112 | 1000 | 0 | 0 | 0 |  |  |  |
| 117 | 1000 | 0 | 0 | 0 |  |  |  |
| 122 | 1000 | 0 | 0 | 0 |  |  |  |
| 127 | 1000 | 0 | 0 | 0 |  |  |  |
| 132 | 1000 | 0 | 0 | 0 |  |  |  |
| 137 | 1000 | 0 | 0 | 0 |  |  |  |
