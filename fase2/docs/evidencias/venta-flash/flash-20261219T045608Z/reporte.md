# Reporte de la venta flash `flash-20261219T045608Z`

| Qué se comprueba | Resultado | Detalle |
| --- | --- | --- |
| Cero sobreventa | PASA | 147 vendidos de 1000, con 147 órdenes completadas, 147 cobros y 147 boletos; 0 asientos con dos dueños, 0 filas en las auditorías, 0 compras sin terminar |
| Compras completas | **FALLA** | 147 de 982 reservas logradas terminaron en boleto, 835 se quedaron sin terminar; la base tiene 147 vendidos |
| Objetivo de p95 | **FALLA** | 3963 ms en las respuestas válidas (objetivo: menos de 250) y 4350 ms en las reservas logradas (objetivo: menos de 1000) |
| Carga sostenida | **FALLA** | 500 de 500 usuarios durante 120 s, 65.17% de reservas sin respuesta válida, 0 respuestas inválidas |
| Escalado de Inventario | PASA | de 1 a 2 réplicas; la primera nueva quedó lista -45 s después de abrir |

## Parámetros

| Parámetro | Valor |
| --- | --- |
| corrida | flash-20261219T045608Z |
| entorno | cluster |
| commit | 29c56913b6d8 con cambios sin commit |
| carga | 500 usuarios virtuales, subida de 30 s, venta abierta 120 s |
| mezcla | pausa media 0.5 s, 0.1 de las acciones miran el mapa, 0.3 de las reservas van al palco, CrearOrden se intenta hasta 6 veces |
| compradores | 50 identidades de Keycloak, cada una con su token |
| evento | 8ce403af-99b0-4d58-8e7e-3043f4060261, 1000 asientos |
| objetivo | p95 de ReservarAsiento menor que 250 ms en las respuestas válidas y que 1000 ms en las logradas (ADR-012) |
| herramienta | grafana/k6:2.4.0 |
| origen de la carga | WSL del integrante por internet |
| conexión TCP desde el origen | 84.7 ms |
| imagen de inventario | ghcr.io/isaacloarca/ticketera-inventario:29c56913b6d8 |
| imagen de monolito | ghcr.io/isaacloarca/ticketera-monolito:29c56913b6d8 |
| imagen de pagos | ghcr.io/isaacloarca/ticketera-pagos:29c56913b6d8 |

## Latencia vista por el cliente, en milisegundos

| Llamada | Cantidad | p50 | p95 | p99 | Máximo |
| --- | --- | --- | --- | --- | --- |
| **ReservarAsiento, respuestas válidas** | 5986 | 1560 | 3963 | 4818 | 5001 |
| — reservas logradas | 982 | 2320 | 4350 | 4971 | 5001 |
| — asiento ya ocupado | 5004 | 1376 | 3887 | 4784 | 4994 |
| — fallidas (fuera del objetivo) | 11200 | 1793 | 5001 | 5002 | 5121 |
| ObtenerDisponibilidad | 1170 | 720 | 3901 | 4633 | 4968 |
| CrearOrden | 147 | 947 | 2449 | 3231 | 4464 |
| Compra completa, hasta el boleto | 147 | 64474 | 80311 | 82187 | 82814 |

Con la venta abierta se atendieron 50 respuestas válidas de `ReservarAsiento` por segundo.

## Qué recibieron los compradores

| Respuesta | Cantidad |
| --- | --- |
| Reservas logradas | 982 |
| Rechazos por asiento ocupado | 5004 |
| Rechazos por saturación | 9857 |
| Errores técnicos | 7985 |
| Reintentos con la misma clave | 14226 |
| Compras completadas | 147 |
| Compras no completadas | 835 |

## Estado final en las bases de datos

| Dato | Valor |
| --- | --- |
| capacidad | 1000 |
| vendidos | 147 |
| reservados | 842 |
| disponibles | 11 |
| reservas_creadas | 989 |
| compradores_distintos | 50 |
| asientos_con_dos_duenos | 0 |
| ordenes_completadas | 147 |
| ordenes_en_curso | 0 |
| boletos | 147 |
| cobros_aprobados | 147 |
| auditoria_inventario | 0 |
| auditoria_ordenes | 0 |
| diferencias_inventario_ordenes | 0 |

## Evolución

El segundo 0 es la apertura de la venta. Las réplicas son las de Inventario.

| Segundo | vendidos | reservados | ordenes_en_curso | outbox_pendiente | replicas_deseadas | replicas_listas | cpu_pct |
| --- | --- | --- | --- | --- | --- | --- | --- |
| -45 | 0 | 0 | 0 | 0 | 2 | 2 | 3 |
| -40 | 0 | 0 | 0 | 0 | 2 | 2 | 6 |
| -35 | 0 | 0 | 0 | 0 | 2 | 2 | 6 |
| -30 | 0 | 0 | 0 | 0 | 2 | 2 | 6 |
| -25 | 0 | 0 | 0 | 0 | 2 | 2 | 6 |
| -20 | 0 | 0 | 0 | 0 | 2 | 2 | 43 |
| -15 | 0 | 0 | 0 | 0 | 2 | 1 | 43 |
| -10 | 0 | 0 | 0 | 0 | 2 | 1 | 43 |
| -5 | 0 | 0 | 0 | 0 | 2 | 1 |  |
| -0 | 0 | 21 | 0 | 55 | 2 | 1 |  |
| 5 | 0 | 55 | 0 | 57 | 2 | 1 |  |
| 10 | 0 | 102 | 0 | 75 | 2 | 1 |  |
| 15 | 0 | 162 | 0 | 93 | 2 | 1 |  |
| 20 | 0 | 247 | 0 | 170 | 2 | 1 |  |
| 25 | 0 | 346 | 0 | 223 | 2 | 1 |  |
| 30 | 0 | 439 | 0 | 293 | 2 | 1 |  |
| 35 | 0 | 526 | 0 | 307 | 2 | 1 |  |
| 40 | 0 | 590 | 0 | 323 | 2 | 1 |  |
| 45 | 0 | 654 | 0 | 384 | 2 | 1 |  |
| 50 | 0 | 687 | 0 | 369 | 2 | 1 |  |
| 55 | 0 | 722 | 0 | 346 | 3 | 1 | 173 |
| 60 | 0 | 757 | 0 | 341 | 3 | 1 | 173 |
| 65 | 0 | 786 | 0 | 309 | 3 | 1 | 173 |
| 70 | 0 | 819 | 0 | 292 | 3 | 2 | 149 |
| 75 | 0 | 845 | 0 | 223 | 3 | 2 | 149 |
| 80 | 0 | 884 | 20 | 195 | 3 | 2 | 149 |
| 85 | 0 | 905 | 66 | 148 | 3 | 2 | 149 |
| 90 | 3 | 919 | 84 | 83 | 3 | 2 | 149 |
| 95 | 7 | 934 | 98 | 43 | 3 | 2 | 149 |
| 100 | 14 | 940 | 101 | 13 | 3 | 2 | 132 |
| 105 | 23 | 941 | 98 | 3 | 3 | 2 | 132 |
| 110 | 30 | 941 | 99 | 3 | 3 | 2 | 138 |
| 116 | 37 | 946 | 102 | 10 | 3 | 2 | 138 |
| 121 | 40 | 949 | 102 | 0 | 3 | 2 | 138 |
| 126 | 40 | 949 | 103 | 0 | 3 | 2 | 138 |
| 131 | 44 | 945 | 103 | 0 | 3 | 2 | 138 |
| 136 | 44 | 945 | 103 | 0 | 3 | 2 | 138 |
| 141 | 44 | 945 | 103 | 0 | 3 | 2 | 138 |
| 146 | 44 | 945 | 103 | 0 | 3 | 2 | 89 |
| 151 | 46 | 943 | 101 | 0 | 3 | 2 | 89 |
| 156 | 71 | 918 | 51 | 0 | 3 | 2 | 89 |
| 161 | 96 | 893 | 51 | 0 | 3 | 2 | 12 |
| 166 | 125 | 864 | 1 | 0 | 3 | 2 | 12 |
| 171 | 146 | 843 | 0 | 0 | 3 | 2 | 34 |
| 176 | 147 | 842 | 0 | 0 | 3 | 2 | 34 |
| 181 | 147 | 842 | 0 | 0 | 3 | 2 | 34 |
| 186 | 147 | 842 | 0 | 0 | 3 | 2 | 34 |
