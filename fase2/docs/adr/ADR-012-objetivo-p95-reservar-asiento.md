# ADR-012: Objetivo de p95 para `ReservarAsiento` y cómo se mide

- **Estado:** aceptado (revisado por el equipo el 2026-12-19). Propuesto por Operación (T13) el 2026-12-16. El objetivo quedó fijo antes de la corrida oficial y no se cumplió (ver "Resultado oficial").
- **Fecha:** 2026-12-16
- **Relacionado:** [ADR-002](ADR-002-estrategia-contra-sobreventa.md), [ADR-011](ADR-011-fachada-envoy-por-metodo.md), [`acuerdos-infra.md`](../acuerdos-infra.md) §10, [`pruebas/venta-flash`](../../pruebas/venta-flash/README.md).

## Contexto

El enunciado pide una venta flash con al menos 500 usuarios virtuales durante 2 minutos contra un evento de 1,000 asientos, y un objetivo de p95 para `ReservarAsiento` que se compare con lo medido. No dice el valor, ni qué llamadas cuentan, ni qué hace cada usuario.

Definir qué llamadas cuentan es lo más importante. Los 1,000 asientos se agotan en menos de un minuto y el resto de la prueba son rechazos, que son mucho más rápidos que una reserva. En la línea base hubo 91,494 rechazos y 1,000 reservas: el p95 de todo junto dio 4 ms y el de las reservas, 181 ms. Con un solo número, la venta podría ser lenta sin que se notara.

## Decisión

### Objetivo

| Población | Objetivo | Por qué |
|---|---|---|
| Respuestas válidas: reservas logradas y rechazos por asiento ocupado | **p95 menor que 250 ms** | es lo que percibe cualquier comprador cuando elige un asiento |
| Solo reservas logradas | **p95 menor que 1 s** | casi todas caen en los primeros segundos, con los 500 usuarios a la vez; por encima de 1 s la persona siente que la página se detuvo y vuelve a intentar |

Se tienen que cumplir **los dos**. El límite de 250 ms coincide con un corte del histograma `grpc_server_handling_seconds` (0.25), así que en Grafana se puede ver qué parte de las llamadas lo cumple sin interpolar. Ese histograma mide dentro del servidor y no tiene la etiqueta `grpc_code`: acompaña al primer objetivo, pero no puede separar las reservas logradas.

### Qué se mide

- **Dónde:** en el cliente, con k6. Incluye la red, la fachada, la espera en cola y la base.
- **Cuándo:** solo con la venta abierta, los 120 s con 500 usuarios. La subida y la bajada no cuentan.
- **Unidad:** cada llamada. Un reintento es otra llamada.
- **Fuera del p95, pero con límite propio:** errores técnicos y rechazos por saturación. Juntos no pueden pasar del **1 %** de las llamadas a `ReservarAsiento`; si no, un sistema que rechaza todo al instante cumpliría el objetivo.
- **Origen de la carga:** una máquina que no sea nodo del clúster, en la misma red. Si se lanza por internet se anota, junto con el tiempo de conexión que mide el script; el objetivo no cambia.

### Qué hace cada usuario

El enunciado no fija la mezcla. Se propone esta:

| Parámetro | Valor |
|---|---|
| Entrada | 0 a 500 usuarios en 30 s; cada uno mira el mapa y espera la apertura |
| Apertura | los 500 a la vez |
| Acción | 90 % reservar, 10 % mirar el mapa |
| Asiento | 30 % de las reservas van al palco, que tiene 100 asientos; el resto, a cualquiera |
| Quien logra la reserva | crea la orden y la consulta hasta tener el boleto |
| Pausa entre acciones | 0.5 s en promedio |
| Reintentos | hasta 3 intentos con la misma clave, solo ante saturación o fallas técnicas; `CrearOrden`, hasta 6, porque el contrato indica reintentar con la misma reserva ante `INVENTARIO_NO_DISPONIBLE` |
| Compradores | 50 cuentas de Keycloak |

La pausa se eligió por el HPA. Con 1 s, cada réplica de Inventario usó entre 14 % y 19 % de un núcleo después de agotarse los asientos, alrededor del objetivo del HPA (60 % de 250m, que son 150m). En ese punto el HPA no tiene por qué escalar. Con 0.5 s llega casi el doble de llamadas: en la corrida 6 cada réplica usó entre 28 % y 36 % de un núcleo con la venta abierta, el doble del objetivo.

## Línea base

Corridas locales del 2026-12-16 y el 2026-12-17, [con su evidencia](../evidencias/venta-flash/linea-base/LEEME.md): dos réplicas de Inventario y una del monolito, con 1.5 CPU cada una, y la fachada real, sin Kubernetes y con la carga en la misma máquina. **No demuestran el cumplimiento:** solo sirven para poner un objetivo razonable.

| Corrida | Pausa | Reservas por segundo, con rechazos | p95 válidas | p95 logradas |
|---|---|---|---|---|
| 1, con los servicios recién arrancados | 1 s | 394 | 4 ms | 422 ms |
| 2, en caliente | 1 s | 398 | 3 ms | 232 ms |
| 3, en caliente, con la mezcla propuesta | 0.5 s | 771 | 4 ms | 181 ms |
| 6, la mezcla propuesta, con Pagos por gRPC y el bulkhead del monolito | 0.5 s | 766 | 5 ms | 158 ms |

En la apertura, unas 450 reservas compiten por 20 conexiones a la base (10 por réplica). Esa cola explica la diferencia entre las dos poblaciones. La corrida 5 (la 6 con solo 3 intentos de `CrearOrden`) cumplió el p95, pero 115 compradores perdieron la compra: el bulkhead del monolito hacia Inventario (10 llamadas a la vez, sin espera) rechazó la ráfaga de órdenes que sigue a la apertura. El reporte ahora lo comprueba en "Compras completas". Un clúster con menos CPU y con red de por medio va a ser más lento, y por eso el objetivo deja margen.

## Alternativas descartadas

- **Un solo p95 para todo.** Lo dominan los rechazos, como muestra la línea base.
- **Medir solo en el servidor.** No ve la red, la fachada ni la espera antes de llegar al servicio.
- **Un evento con más asientos para que la venta dure los 2 minutos.** El enunciado pide 1,000, y agotarse es lo normal en una venta flash.
- **Fijar el objetivo después de medir en el clúster.** Se cumpliría siempre.

## Consecuencias

- Se puede hacer una corrida piloto en el clúster. Si muestra que el objetivo no es realista, se cambia **en este ADR, con su motivo y antes de la corrida oficial**. Después no se toca: si no se cumple, se reporta así.
- Los usuarios esperan la respuesta antes de seguir, así que un sistema lento recibe menos llamadas y el p95 sale algo mejor que con llegadas independientes. Por eso el reporte incluye las respuestas por segundo.
- 500 usuarios no llenan el límite de la fachada (512 llamadas en curso por destino). El rechazo por saturación se prueba aparte.

## Resultado oficial

Corrida [`flash-20261219T040837Z`](../evidencias/venta-flash/flash-20261219T040837Z/reporte.md) del 2026-12-19, en el clúster de GCP con la configuración final (commit `29c56913b6d8`). La carga salió del WSL de un integrante por internet, con 83.6 ms de conexión TCP. El objetivo no se cambió.

| Población | Objetivo | Medido | ¿Cumple? |
|---|---|---|---|
| Respuestas válidas | menos de 250 ms | 627 ms | No |
| Reservas logradas | menos de 1 s | 1,015 ms | No |
| Sin respuesta válida | 1 % como máximo | 22.72 % | No |

Lo que sí se cumple es lo que protege el negocio: 992 asientos vendidos, con el mismo número de órdenes, cobros y boletos, 0 asientos con dos dueños y 0 filas en las auditorías.

Hubo una corrida anterior, [`flash-20261219T031609Z`](../evidencias/venta-flash/flash-20261219T031609Z/reporte.md), con el mismo commit y la misma mezcla pero con el disco pd-standard en el nodo de datos: 1,776 ms, 2,266 ms y 7.55 %. Su `vmstat` mostró que el disco de PostgreSQL era el cuello de botella, y por eso se pasó a pd-balanced antes de la corrida oficial.

**Por qué no se cumple.** Con el disco nuevo, el límite pasó a ser la CPU de los workers (dos de 2 vCPU). El HPA pidió 6 réplicas de Inventario, pero las nuevas quedaron en `Pending` por `Insufficient cpu`, y las dos réplicas que había rechazaron el exceso por saturación. La cuenta de prueba de GCP no permite más de 8 vCPU. Para cumplir habría que medir con workers más grandes y una máquina de carga en la misma red, sin cambiar el objetivo. El análisis completo está en el [documento técnico, sección 14](../README.md#venta-flash).
