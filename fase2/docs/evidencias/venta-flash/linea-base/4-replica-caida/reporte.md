# Reporte de la venta flash `flash-20261217T033822Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 999 vendidos de 1000, con 999 órdenes completadas, 999 cobros y 999 boletos; 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Compras completas | PASA | 999 de 999 reservas logradas terminaron en boleto, 0 se quedaron sin terminar; la base tiene 999 vendidos |
| Objetivo de p95 | PASA | 137 ms en las respuestas válidas (objetivo: menos de 250) y 244 ms en las reservas logradas (objetivo: menos de 1000) |
| Carga sostenida | PASA | 500 de 500 usuarios durante 40 s, 0.04% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | NO APLICA | Compose no tiene HPA |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261217T033822Z |
| entorno | compose |
| commit | b7047fb05302 con cambios sin commit |
| carga | 500 usuarios virtuales, subida de 10 s, venta abierta 40 s |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | d58a9224-ccc2-420b-bb3e-170fc6c16852, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 250 ms en las respuestas válidas y que 1000 ms en las logradas (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | la misma máquina que el entorno |
| conexión TCP desde el origen | 0.1 ms |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 11351 | 2 | 137 | 552 | 1104 |
| — reservas logradas | 999 | 5 | 244 | 259 | 735 |
| — asiento ya ocupado | 10352 | 2 | 18 | 576 | 1104 |
| — fallidas (fuera del objetivo) | 4 | 87 | 106 | 108 | 109 |
| ObtenerDisponibilidad | 1847 | 10 | 77 | 475 | 724 |
| CrearOrden | 999 | 6 | 221 | 258 | 299 |
| Compra completa, hasta el boleto | 999 | 8137 | 10205 | 10516 | 10936 |

Con la venta abierta se atendieron 284 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 999 |
| Rechazos por asiento ocupado | 10352 |
| Rechazos por saturación | 0 |
| Errores técnicos | 5 |
| Reintentos con la misma clave | 5 |
| Compras completadas | 999 |
| Compras no completadas | 0 |

## Estado final en las bases de datos

| Dato | Valor |
| --- | --- |
| capacidad | 1000 |
| vendidos | 999 |
| reservados | 0 |
| disponibles | 1 |
| reservas_creadas | 999 |
| compradores_distintos | 50 |
| asientos_con_dos_duenos | 0 |
| ordenes_completadas | 999 |
| ordenes_en_curso | 0 |
| boletos | 999 |
| cobros_aprobados | 999 |
| auditoria_inventario | 0 |
| auditoria_ordenes | 0 |
| diferencias_inventario_ordenes | 0 |

## Evolución

El segundo 0 es la apertura de la venta. Las réplicas son las de Inventario.

| Segundo | vendidos | reservados | ordenes_en_curso | outbox_pendiente | replicas_deseadas | replicas_listas | cpu_pct |
| --- | --- | --- | --- | --- | --- | --- | --- |
| -13 | 0 | 0 | 0 | 0 |  |  |  |
| -8 | 0 | 0 | 0 | 0 |  |  |  |
| -3 | 0 | 0 | 0 | 0 |  |  |  |
| 2 | 43 | 377 | 376 | 503 |  |  |  |
| 7 | 250 | 367 | 374 | 244 |  |  |  |
| 12 | 450 | 291 | 286 | 190 |  |  |  |
| 17 | 651 | 211 | 205 | 49 |  |  |  |
| 22 | 816 | 131 | 129 | 53 |  |  |  |
| 27 | 974 | 14 | 7 | 9 |  |  |  |
| 32 | 997 | 2 | 1 | 2 |  |  |  |
| 37 | 999 | 0 | 0 | 0 |  |  |  |
| 42 | 999 | 0 | 0 | 0 |  |  |  |
| 47 | 999 | 0 | 0 | 0 |  |  |  |
| 52 | 999 | 0 | 0 | 0 |  |  |  |
| 57 | 999 | 0 | 0 | 0 |  |  |  |
