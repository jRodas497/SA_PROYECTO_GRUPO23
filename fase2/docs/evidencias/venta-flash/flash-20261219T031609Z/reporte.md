# Reporte de la venta flash `flash-20261219T031609Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 990 vendidos de 1000, con 990 órdenes completadas, 990 cobros y 990 boletos; 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Compras completas | **FALLA** | 953 de 1000 reservas logradas terminaron en boleto, 47 se quedaron sin terminar; la base tiene 990 vendidos |
| Objetivo de p95 | **FALLA** | 1776 ms en las respuestas válidas (objetivo: menos de 250) y 2266 ms en las reservas logradas (objetivo: menos de 1000) |
| Carga sostenida | **FALLA** | 500 de 500 usuarios durante 120 s, 7.55% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | PASA | de 2 a 3 réplicas; la primera nueva quedó lista 70 s después de abrir |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261219T031609Z |
| entorno | cluster |
| commit | 29c56913b6d8 |
| carga | 500 usuarios virtuales, subida de 30 s, venta abierta 120 s |
| mezcla | pausa media 0.5 s, 0.1 de las acciones miran el mapa, 0.3 de las reservas van al palco, CrearOrden se intenta hasta 6 veces |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | 5bdffd98-c1ca-4cc7-9ba2-015a6a04aa04, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 250 ms en las respuestas válidas y que 1000 ms en las logradas (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | WSL del integrante por internet |
| conexión TCP desde el origen | 84.9 ms |
| imagen de inventario | ghcr.io/isaacloarca/ticketera-inventario:29c56913b6d8 |
| imagen de monolito | ghcr.io/isaacloarca/ticketera-monolito:29c56913b6d8 |
| imagen de pagos | ghcr.io/isaacloarca/ticketera-pagos:29c56913b6d8 |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 14050 | 157 | 1776 | 2819 | 4991 |
| — reservas logradas | 1000 | 178 | 2266 | 3078 | 4386 |
| — asiento ya ocupado | 13050 | 154 | 1734 | 2717 | 4991 |
| — fallidas (fuera del objetivo) | 1148 | 1036 | 2356 | 5001 | 5001 |
| ObtenerDisponibilidad | 2091 | 334 | 1711 | 2848 | 4625 |
| CrearOrden | 990 | 230 | 1226 | 2395 | 4455 |
| Compra completa, hasta el boleto | 953 | 43807 | 82987 | 90303 | 91191 |

Con la venta abierta se atendieron 117 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 1000 |
| Rechazos por asiento ocupado | 13050 |
| Rechazos por saturación | 3286 |
| Errores técnicos | 947 |
| Reintentos con la misma clave | 4084 |
| Compras completadas | 953 |
| Compras no completadas | 47 |

## Estado final en las bases de datos

| Dato | Valor |
| --- | --- |
| capacidad | 1000 |
| vendidos | 990 |
| reservados | 10 |
| disponibles | 0 |
| reservas_creadas | 1000 |
| compradores_distintos | 50 |
| asientos_con_dos_duenos | 0 |
| ordenes_completadas | 990 |
| ordenes_en_curso | 0 |
| boletos | 990 |
| cobros_aprobados | 990 |
| auditoria_inventario | 0 |
| auditoria_ordenes | 0 |
| diferencias_inventario_ordenes | 0 |

## Evolución

El segundo 0 es la apertura de la venta. Las réplicas son las de Inventario.

| Segundo | vendidos | reservados | ordenes_en_curso | outbox_pendiente | replicas_deseadas | replicas_listas | cpu_pct |
| --- | --- | --- | --- | --- | --- | --- | --- |
| -40 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -35 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -30 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -25 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -20 | 0 | 0 | 0 | 0 | 2 | 2 | 5 |
| -15 | 0 | 0 | 0 | 0 | 2 | 2 | 5 |
| -10 | 0 | 0 | 0 | 0 | 2 | 2 | 5 |
| -5 | 0 | 0 | 0 | 0 | 3 | 2 | 69 |
| 0 | 0 | 241 | 32 | 303 | 3 | 2 | 69 |
| 5 | 4 | 441 | 214 | 606 | 3 | 2 | 69 |
| 10 | 21 | 484 | 465 | 603 | 3 | 2 | 73 |
| 15 | 49 | 486 | 471 | 270 | 3 | 2 | 73 |
| 20 | 84 | 488 | 473 | 114 | 3 | 2 | 73 |
| 25 | 114 | 484 | 462 | 1 | 6 | 2 | 180 |
| 30 | 144 | 479 | 468 | 25 | 6 | 2 | 180 |
| 35 | 189 | 477 | 456 | 13 | 6 | 2 | 180 |
| 40 | 223 | 479 | 462 | 23 | 6 | 2 | 102 |
| 45 | 295 | 450 | 443 | 51 | 6 | 2 | 102 |
| 50 | 335 | 470 | 452 | 30 | 6 | 2 | 102 |
| 55 | 388 | 443 | 426 | 22 | 6 | 2 | 107 |
| 60 | 429 | 438 | 426 | 21 | 6 | 2 | 107 |
| 65 | 467 | 435 | 422 | 25 | 6 | 2 | 107 |
| 70 | 516 | 415 | 409 | 10 | 6 | 3 | 114 |
| 75 | 551 | 394 | 376 | 14 | 6 | 3 | 114 |
| 80 | 598 | 361 | 340 | 3 | 6 | 3 | 114 |
| 85 | 649 | 321 | 304 | 3 | 6 | 3 | 118 |
| 90 | 707 | 278 | 251 | 12 | 6 | 3 | 118 |
| 95 | 758 | 234 | 204 | 8 | 6 | 3 | 118 |
| 100 | 810 | 186 | 173 | 0 | 6 | 3 | 141 |
| 105 | 817 | 183 | 166 | 0 | 6 | 3 | 141 |
| 110 | 833 | 167 | 148 | 0 | 6 | 3 | 177 |
| 116 | 848 | 152 | 139 | 1 | 6 | 3 | 177 |
| 121 | 892 | 108 | 64 | 21 | 6 | 3 | 177 |
| 126 | 990 | 10 | 0 | 0 | 6 | 3 | 177 |
| 131 | 990 | 10 | 0 | 0 | 6 | 3 | 184 |
| 136 | 990 | 10 | 0 | 0 | 6 | 3 | 184 |
| 141 | 990 | 10 | 0 | 0 | 6 | 3 | 184 |
| 146 | 990 | 10 | 0 | 0 | 6 | 3 | 14 |
