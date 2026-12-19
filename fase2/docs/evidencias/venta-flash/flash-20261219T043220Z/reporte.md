# Reporte de la venta flash `flash-20261219T043220Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 742 vendidos de 1000, con 742 órdenes completadas, 742 cobros y 742 boletos; 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Compras completas | **FALLA** | 605 de 839 reservas logradas terminaron en boleto, 234 se quedaron sin terminar; la base tiene 742 vendidos |
| Objetivo de p95 | **FALLA** | 3399 ms en las respuestas válidas (objetivo: menos de 250) y 3910 ms en las reservas logradas (objetivo: menos de 1000) |
| Carga sostenida | **FALLA** | 500 de 500 usuarios durante 120 s, 51.70% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | PASA | de 1 a 2 réplicas; la primera nueva quedó lista -38 s después de abrir |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261219T043220Z |
| entorno | cluster |
| commit | 29c56913b6d8 con cambios sin commit |
| carga | 500 usuarios virtuales, subida de 30 s, venta abierta 120 s |
| mezcla | pausa media 0.5 s, 0.1 de las acciones miran el mapa, 0.3 de las reservas van al palco, CrearOrden se intenta hasta 6 veces |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | dfdeaa9d-3214-45af-a07a-d6df88142e96, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 250 ms en las respuestas válidas y que 1000 ms en las logradas (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | WSL del integrante por internet |
| conexión TCP desde el origen | 84.8 ms |
| imagen de inventario | ghcr.io/isaacloarca/ticketera-inventario:29c56913b6d8 |
| imagen de monolito | ghcr.io/isaacloarca/ticketera-monolito:29c56913b6d8 |
| imagen de pagos | ghcr.io/isaacloarca/ticketera-pagos:29c56913b6d8 |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 7068 | 1208 | 3399 | 4436 | 4998 |
| — reservas logradas | 839 | 2082 | 3910 | 4900 | 4987 |
| — asiento ya ocupado | 6229 | 1041 | 3041 | 4150 | 4998 |
| — fallidas (fuera del objetivo) | 7565 | 2284 | 5001 | 5002 | 5008 |
| ObtenerDisponibilidad | 1271 | 584 | 3129 | 4210 | 4841 |
| CrearOrden | 742 | 571 | 1606 | 1942 | 3643 |
| Compra completa, hasta el boleto | 605 | 16540 | 41768 | 59399 | 89278 |

Con la venta abierta se atendieron 59 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 839 |
| Rechazos por asiento ocupado | 6229 |
| Rechazos por saturación | 6550 |
| Errores técnicos | 3321 |
| Reintentos con la misma clave | 7998 |
| Compras completadas | 605 |
| Compras no completadas | 234 |

## Estado final en las bases de datos

| Dato | Valor |
| --- | --- |
| capacidad | 1000 |
| vendidos | 742 |
| reservados | 257 |
| disponibles | 1 |
| reservas_creadas | 999 |
| compradores_distintos | 50 |
| asientos_con_dos_duenos | 0 |
| ordenes_completadas | 742 |
| ordenes_en_curso | 0 |
| boletos | 742 |
| cobros_aprobados | 742 |
| auditoria_inventario | 0 |
| auditoria_ordenes | 0 |
| diferencias_inventario_ordenes | 0 |

## Evolución

El segundo 0 es la apertura de la venta. Las réplicas son las de Inventario.

| Segundo | vendidos | reservados | ordenes_en_curso | outbox_pendiente | replicas_deseadas | replicas_listas | cpu_pct |
| --- | --- | --- | --- | --- | --- | --- | --- |
| -38 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -33 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -27 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -22 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -17 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -12 | 0 | 0 | 0 | 0 | 2 | 2 | 5 |
| -7 | 0 | 0 | 0 | 0 | 2 | 1 | 5 |
| -2 | 0 | 0 | 0 | 27 | 2 | 1 | 5 |
| 3 | 0 | 124 | 10 | 121 | 2 | 1 |  |
| 8 | 0 | 145 | 10 | 143 | 2 | 1 |  |
| 13 | 0 | 194 | 45 | 278 | 2 | 1 |  |
| 18 | 24 | 271 | 93 | 328 | 2 | 1 |  |
| 23 | 39 | 295 | 89 | 344 | 2 | 1 |  |
| 28 | 46 | 304 | 79 | 354 | 2 | 1 |  |
| 33 | 75 | 275 | 40 | 391 | 2 | 1 | 131 |
| 39 | 114 | 318 | 64 | 468 | 2 | 1 | 131 |
| 44 | 160 | 333 | 79 | 521 | 2 | 1 | 131 |
| 49 | 189 | 372 | 114 | 602 | 2 | 1 | 131 |
| 54 | 217 | 439 | 172 | 710 | 2 | 1 | 131 |
| 59 | 241 | 505 | 243 | 738 | 2 | 1 | 131 |
| 64 | 263 | 543 | 297 | 822 | 3 | 1 | 155 |
| 69 | 303 | 553 | 296 | 770 | 3 | 2 | 155 |
| 74 | 338 | 554 | 307 | 708 | 3 | 2 | 155 |
| 79 | 390 | 519 | 253 | 563 | 3 | 2 | 155 |
| 84 | 450 | 477 | 214 | 491 | 3 | 2 | 155 |
| 89 | 528 | 413 | 164 | 393 | 3 | 2 | 155 |
| 94 | 542 | 413 | 168 | 255 | 3 | 2 | 155 |
| 99 | 553 | 417 | 171 | 122 | 3 | 2 | 155 |
| 104 | 570 | 409 | 163 | 2 | 3 | 2 | 155 |
| 109 | 570 | 423 | 163 | 0 | 3 | 2 | 146 |
| 114 | 570 | 426 | 164 | 0 | 3 | 2 | 146 |
| 119 | 570 | 429 | 164 | 0 | 3 | 2 | 146 |
| 124 | 570 | 429 | 163 | 4 | 3 | 2 | 152 |
| 129 | 587 | 412 | 149 | 4 | 3 | 2 | 152 |
| 134 | 602 | 397 | 137 | 0 | 3 | 2 | 152 |
| 139 | 605 | 394 | 137 | 0 | 3 | 2 | 51 |
| 144 | 605 | 394 | 137 | 0 | 3 | 2 | 51 |
| 149 | 605 | 394 | 112 | 28 | 3 | 2 | 51 |
| 154 | 655 | 344 | 87 | 0 | 3 | 2 | 23 |
| 159 | 655 | 344 | 87 | 0 | 3 | 2 | 23 |
| 164 | 655 | 344 | 87 | 0 | 3 | 2 | 23 |
| 169 | 705 | 294 | 37 | 0 | 3 | 2 | 31 |
| 174 | 705 | 294 | 37 | 0 | 3 | 2 | 31 |
| 179 | 705 | 294 | 37 | 0 | 3 | 2 | 31 |
| 184 | 731 | 268 | 0 | 0 | 3 | 2 | 22 |
| 189 | 742 | 257 | 0 | 0 | 3 | 2 | 22 |
| 194 | 742 | 257 | 0 | 0 | 3 | 2 | 22 |
| 199 | 742 | 257 | 0 | 0 | 3 | 2 | 11 |
