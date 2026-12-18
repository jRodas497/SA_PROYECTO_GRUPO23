# Reporte de la venta flash `flash-20261218T020305Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 1000 vendidos de 1000, con 1000 órdenes completadas, 1000 cobros y 1000 boletos; 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Compras completas | PASA | 1000 de 1000 reservas logradas terminaron en boleto, 0 se quedaron sin terminar; la base tiene 1000 vendidos |
| Objetivo de p95 | PASA | 5 ms en las respuestas válidas (objetivo: menos de 250) y 158 ms en las reservas logradas (objetivo: menos de 1000) |
| Carga sostenida | PASA | 500 de 500 usuarios durante 120 s, 0.34% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | NO APLICA | Compose no tiene HPA |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261218T020305Z |
| entorno | compose |
| commit | 541992ea99fc con cambios sin commit |
| carga | 500 usuarios virtuales, subida de 30 s, venta abierta 120 s |
| mezcla | pausa media 0.5 s, 0.1 de las acciones miran el mapa, 0.3 de las reservas van al palco, CrearOrden se intenta hasta 6 veces |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | c8604ae5-5abf-477c-8c01-eff1c313c584, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 250 ms en las respuestas válidas y que 1000 ms en las logradas (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | la misma máquina que el entorno |
| conexión TCP desde el origen | 0.1 ms |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 91944 | 2 | 5 | 13 | 178 |
| — reservas logradas | 1000 | 5 | 158 | 173 | 178 |
| — asiento ya ocupado | 90944 | 2 | 5 | 12 | 176 |
| — fallidas (fuera del objetivo) | 314 | 105 | 140 | 142 | 144 |
| ObtenerDisponibilidad | 10669 | 10 | 20 | 34 | 205 |
| CrearOrden | 1000 | 5 | 91 | 114 | 140 |
| Compra completa, hasta el boleto | 1000 | 9412 | 11656 | 12073 | 13196 |

Con la venta abierta se atendieron 766 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 1000 |
| Rechazos por asiento ocupado | 90944 |
| Rechazos por saturación | 346 |
| Errores técnicos | 130 |
| Reintentos con la misma clave | 476 |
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
| 2 | 64 | 422 | 426 | 605 |  |  |  |
| 7 | 271 | 400 | 394 | 315 |  |  |  |
| 12 | 449 | 359 | 350 | 280 |  |  |  |
| 17 | 667 | 268 | 256 | 58 |  |  |  |
| 22 | 847 | 134 | 122 | 26 |  |  |  |
| 27 | 998 | 1 | 0 | 2 |  |  |  |
| 32 | 1000 | 0 | 0 | 0 |  |  |  |
| 37 | 1000 | 0 | 0 | 0 |  |  |  |
| 42 | 1000 | 0 | 0 | 0 |  |  |  |
| 47 | 1000 | 0 | 0 | 0 |  |  |  |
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
