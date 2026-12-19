# Reporte de la venta flash `flash-20261219T040837Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 992 vendidos de 1000, con 992 órdenes completadas, 992 cobros y 992 boletos; 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Compras completas | **FALLA** | 992 de 1000 reservas logradas terminaron en boleto, 8 se quedaron sin terminar; la base tiene 992 vendidos |
| Objetivo de p95 | **FALLA** | 627 ms en las respuestas válidas (objetivo: menos de 250) y 1015 ms en las reservas logradas (objetivo: menos de 1000) |
| Carga sostenida | **FALLA** | 500 de 500 usuarios durante 120 s, 22.72% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | **FALLA** | se quedó en 2 réplicas |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261219T040837Z |
| entorno | cluster |
| commit | 29c56913b6d8 |
| carga | 500 usuarios virtuales, subida de 30 s, venta abierta 120 s |
| mezcla | pausa media 0.5 s, 0.1 de las acciones miran el mapa, 0.3 de las reservas van al palco, CrearOrden se intenta hasta 6 veces |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | c18463f2-ee90-4c04-a5f7-2307951a284e, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 250 ms en las respuestas válidas y que 1000 ms en las logradas (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | WSL del integrante por internet |
| conexión TCP desde el origen | 83.6 ms |
| imagen de inventario | ghcr.io/isaacloarca/ticketera-inventario:29c56913b6d8 |
| imagen de monolito | ghcr.io/isaacloarca/ticketera-monolito:29c56913b6d8 |
| imagen de pagos | ghcr.io/isaacloarca/ticketera-pagos:29c56913b6d8 |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 32530 | 294 | 627 | 891 | 1784 |
| — reservas logradas | 1000 | 203 | 1015 | 1210 | 1692 |
| — asiento ya ocupado | 31530 | 296 | 600 | 826 | 1784 |
| — fallidas (fuera del objetivo) | 9563 | 87 | 208 | 329 | 1338 |
| ObtenerDisponibilidad | 4192 | 505 | 890 | 1163 | 1541 |
| CrearOrden | 992 | 195 | 1075 | 1508 | 2423 |
| Compra completa, hasta el boleto | 992 | 21560 | 52252 | 68209 | 69433 |

Con la venta abierta se atendieron 271 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 1000 |
| Rechazos por asiento ocupado | 31530 |
| Rechazos por saturación | 10787 |
| Errores técnicos | 1127 |
| Reintentos con la misma clave | 10880 |
| Compras completadas | 992 |
| Compras no completadas | 8 |

## Estado final en las bases de datos

| Dato | Valor |
| --- | --- |
| capacidad | 1000 |
| vendidos | 992 |
| reservados | 8 |
| disponibles | 0 |
| reservas_creadas | 1000 |
| compradores_distintos | 50 |
| asientos_con_dos_duenos | 0 |
| ordenes_completadas | 992 |
| ordenes_en_curso | 0 |
| boletos | 992 |
| cobros_aprobados | 992 |
| auditoria_inventario | 0 |
| auditoria_ordenes | 0 |
| diferencias_inventario_ordenes | 0 |

## Evolución

El segundo 0 es la apertura de la venta. Las réplicas son las de Inventario.

| Segundo | vendidos | reservados | ordenes_en_curso | outbox_pendiente | replicas_deseadas | replicas_listas | cpu_pct |
| --- | --- | --- | --- | --- | --- | --- | --- |
| -39 | 0 | 0 | 0 | 0 | 2 | 2 | 2 |
| -34 | 0 | 0 | 0 | 0 | 2 | 2 | 1 |
| -29 | 0 | 0 | 0 | 0 | 2 | 2 | 1 |
| -24 | 0 | 0 | 0 | 0 | 2 | 2 | 1 |
| -19 | 0 | 0 | 0 | 0 | 2 | 2 | 3 |
| -14 | 0 | 0 | 0 | 0 | 2 | 2 | 3 |
| -9 | 0 | 0 | 0 | 0 | 2 | 2 | 3 |
| -4 | 0 | 0 | 0 | 0 | 2 | 2 | 27 |
| 1 | 0 | 297 | 126 | 567 | 2 | 2 | 27 |
| 7 | 42 | 464 | 434 | 570 | 2 | 2 | 27 |
| 12 | 129 | 447 | 443 | 312 | 2 | 2 | 16 |
| 17 | 219 | 451 | 442 | 58 | 2 | 2 | 16 |
| 22 | 322 | 434 | 401 | 66 | 2 | 2 | 16 |
| 27 | 424 | 400 | 397 | 25 | 4 | 2 | 171 |
| 32 | 492 | 391 | 371 | 28 | 4 | 2 | 171 |
| 37 | 612 | 337 | 314 | 22 | 4 | 2 | 124 |
| 44 | 679 | 303 | 278 | 9 | 4 | 2 | 124 |
| 49 | 739 | 254 | 236 | 9 | 4 | 2 | 124 |
| 54 | 776 | 224 | 210 | 5 | 4 | 2 | 133 |
| 60 | 815 | 185 | 168 | 4 | 4 | 2 | 133 |
| 67 | 840 | 160 | 140 | 7 | 4 | 2 | 133 |
| 73 | 874 | 126 | 105 | 0 | 6 | 2 | 160 |
| 79 | 901 | 99 | 73 | 5 | 6 | 2 | 160 |
| 88 | 946 | 54 | 34 | 2 | 6 | 2 | 178 |
| 96 | 968 | 32 | 24 | 0 | 6 | 2 | 178 |
| 103 | 970 | 30 | 18 | 1 | 6 | 2 | 191 |
| 111 | 983 | 17 | 4 | 0 | 6 | 2 | 184 |
| 119 | 992 | 8 | 0 | 0 | 6 | 2 | 184 |
| 124 | 992 | 8 | 0 | 0 | 6 | 2 | 184 |
| 129 | 992 | 8 | 0 | 0 | 6 | 2 | 179 |
| 134 | 992 | 8 | 0 | 0 | 6 | 2 | 179 |
| 139 | 992 | 8 | 0 | 0 | 6 | 2 | 179 |
| 144 | 992 | 8 | 0 | 0 | 6 | 2 | 81 |
| 149 | 992 | 8 | 0 | 0 | 6 | 2 | 81 |
