# Reporte de la venta flash `flash-20261218T015610Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 885 vendidos de 1000, con 885 órdenes completadas, 885 cobros y 885 boletos; 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Compras completas | **FALLA** | 885 de 1000 reservas logradas terminaron en boleto, 115 se quedaron sin terminar; la base tiene 885 vendidos |
| Objetivo de p95 | PASA | 8 ms en las respuestas válidas (objetivo: menos de 250) y 299 ms en las reservas logradas (objetivo: menos de 1000) |
| Carga sostenida | PASA | 500 de 500 usuarios durante 120 s, 0.29% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | NO APLICA | Compose no tiene HPA |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261218T015610Z |
| entorno | compose |
| commit | 541992ea99fc con cambios sin commit |
| carga | 500 usuarios virtuales, subida de 30 s, venta abierta 120 s |
| mezcla | pausa media 0.5 s, 0.1 de las acciones miran el mapa, 0.3 de las reservas van al palco |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | a81e8095-6801-4bb3-a9b9-720a44137809, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 250 ms en las respuestas válidas y que 1000 ms en las logradas (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | la misma máquina que el entorno |
| conexión TCP desde el origen | 0.1 ms |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 91537 | 2 | 8 | 24 | 469 |
| — reservas logradas | 1000 | 26 | 299 | 389 | 469 |
| — asiento ya ocupado | 90537 | 2 | 7 | 16 | 463 |
| — fallidas (fuera del objetivo) | 263 | 195 | 224 | 226 | 230 |
| ObtenerDisponibilidad | 10791 | 10 | 26 | 52 | 656 |
| CrearOrden | 885 | 30 | 181 | 277 | 353 |
| Compra completa, hasta el boleto | 885 | 10343 | 13071 | 13602 | 14142 |

Con la venta abierta se atendieron 763 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 1000 |
| Rechazos por asiento ocupado | 90537 |
| Rechazos por saturación | 369 |
| Errores técnicos | 647 |
| Reintentos con la misma clave | 901 |
| Compras completadas | 885 |
| Compras no completadas | 115 |

## Estado final en las bases de datos

| Dato | Valor |
| --- | --- |
| capacidad | 1000 |
| vendidos | 885 |
| reservados | 115 |
| disponibles | 0 |
| reservas_creadas | 1000 |
| compradores_distintos | 50 |
| asientos_con_dos_duenos | 0 |
| ordenes_completadas | 885 |
| ordenes_en_curso | 0 |
| boletos | 885 |
| cobros_aprobados | 885 |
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
| 2 | 12 | 560 | 450 | 780 |  |  |  |
| 7 | 172 | 516 | 396 | 433 |  |  |  |
| 12 | 343 | 473 | 358 | 260 |  |  |  |
| 17 | 520 | 402 | 285 | 197 |  |  |  |
| 22 | 708 | 278 | 160 | 14 |  |  |  |
| 27 | 865 | 134 | 4 | 0 |  |  |  |
| 32 | 884 | 116 | 0 | 1 |  |  |  |
| 37 | 885 | 115 | 0 | 0 |  |  |  |
| 42 | 885 | 115 | 0 | 0 |  |  |  |
| 47 | 885 | 115 | 0 | 0 |  |  |  |
| 52 | 885 | 115 | 0 | 0 |  |  |  |
| 57 | 885 | 115 | 0 | 0 |  |  |  |
| 62 | 885 | 115 | 0 | 0 |  |  |  |
| 67 | 885 | 115 | 0 | 0 |  |  |  |
| 72 | 885 | 115 | 0 | 0 |  |  |  |
| 77 | 885 | 115 | 0 | 0 |  |  |  |
| 82 | 885 | 115 | 0 | 0 |  |  |  |
| 87 | 885 | 115 | 0 | 0 |  |  |  |
| 92 | 885 | 115 | 0 | 0 |  |  |  |
| 97 | 885 | 115 | 0 | 0 |  |  |  |
| 102 | 885 | 115 | 0 | 0 |  |  |  |
| 107 | 885 | 115 | 0 | 0 |  |  |  |
| 112 | 885 | 115 | 0 | 0 |  |  |  |
| 117 | 885 | 115 | 0 | 0 |  |  |  |
| 122 | 885 | 115 | 0 | 0 |  |  |  |
| 127 | 885 | 115 | 0 | 0 |  |  |  |
| 132 | 885 | 115 | 0 | 0 |  |  |  |
| 137 | 885 | 115 | 0 | 0 |  |  |  |
