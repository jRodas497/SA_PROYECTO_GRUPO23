# Línea base local de la venta flash (no es la evidencia oficial)

Fechas: 2026-12-16 (corridas 1 a 4) y 2026-12-17 (5 y 6). Sirve para comprobar que [`pruebas/venta-flash`](../../../../pruebas/venta-flash/README.md) mide bien y para proponer el objetivo del [ADR-012](../../../adr/ADR-012-objetivo-p95-reservar-asiento.md).

**Entorno:** contenedores en una máquina de desarrollo de 12 hilos, con k6 en la misma máquina. Dos réplicas de Inventario con su propia base, una réplica del monolito con `TICKETERA_INVENTARIO_DESTINO=grpc` (1.5 CPU cada una) y la fachada con la configuración que genera su chart. PostgreSQL, Kafka, Schema Registry, Redis y Keycloak reales. En las corridas 1 a 4 los pagos los hace el módulo del monolito. En la 5 y la 6 el monolito ya llama al servicio de Pagos por gRPC, y tiene el límite de entrada y el bulkhead hacia Inventario del ADR-014 (10 llamadas a la vez, sin espera).

| Corrida | Qué cambia | Vendidos | p95 válidas | p95 logradas |
|---|---|---|---|---|
| [1](1-en-frio/reporte.md) | servicios recién arrancados, pausa de 1 s | 1000 | 4 ms | 422 ms |
| [2](2-en-caliente/reporte.md) | la misma carga, en caliente | 1000 | 3 ms | 232 ms |
| [3](3-mezcla-oficial/reporte.md) | pausa de 0.5 s, la mezcla del ADR-012 | 1000 | 4 ms | 181 ms |
| [4](4-replica-caida/reporte.md) | venta de 40 s; una réplica de Inventario se mata con `kill -9` en la apertura | 999 | 137 ms | 244 ms |
| [5](5-pagos-grpc/reporte.md) | Pagos por gRPC; `CrearOrden` se intenta hasta 3 veces | 885 | 8 ms | 299 ms |
| [6](6-pagos-grpc-reintentos/reporte.md) | Pagos por gRPC; `CrearOrden` se intenta hasta 6 veces | 1000 | 5 ms | 158 ms |

En las seis hubo 0 asientos con dos dueños y 0 filas en las auditorías, y las cuentas de órdenes, cobros y boletos coinciden con los asientos vendidos. En la 4 fallaron 5 llamadas por la caída, se repitieron con la misma clave y no duplicaron nada.

**La corrida 5 falla en "Compras completas".** 115 compradores lograron su asiento y no consiguieron crear la orden. El bulkhead del monolito hacia Inventario rechazó 653 llamadas en la ráfaga que sigue a la apertura (`ticketera_resiliencia_bulkhead_rechazos_total{name="inventario"}`; el circuit breaker siguió cerrado). `CrearOrden` respondió `UNAVAILABLE` `INVENTARIO_NO_DISPONIBLE` y, después de tres intentos en poco más de un segundo, esos compradores se rindieron. La base quedó sana: los 115 asientos siguieron apartados hasta que venció la reserva, y una auditoría posterior los encontró disponibles otra vez. El contrato dice que ante ese error el comprador puede reintentar con la misma reserva, así que la prueba ahora lo hace hasta 6 veces (`INTENTOS_COMPRA`). En la corrida 6 hubo 130 rechazos del bulkhead, todos se resolvieron al reintentar y se vendieron los 1,000 asientos. Cada réplica de Inventario usó entre 0.28 y 0.36 núcleos con la venta abierta.

**Qué no demuestra:**

- El escalado: sin Kubernetes no hay HPA.
- El p95 oficial: la máquina, la red y los discos del clúster son otros.

La corrida 1 es anterior al segundo objetivo del ADR-012 y la comparó con 500 ms, el valor provisional de ese momento; por eso su `k6.json` no tiene el dato y `reporte.py` no la vuelve a procesar. Los parámetros de las corridas 1 a 4 no anotan la mezcla, que se agregó después: 10 % de las acciones miran el mapa, 30 % de las reservas van al palco y pausa de 1 s en las corridas 1, 2 y 4.
