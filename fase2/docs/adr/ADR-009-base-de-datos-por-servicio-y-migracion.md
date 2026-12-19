# ADR-009: Una base de datos por servicio y migración de los datos

- **Estado:** aceptado (revisado por el equipo el 2026-12-19). Propuesto por Aplicación el 2026-12-17. Los cortes de Inventario y Pagos, incluido `revocar`, se ejecutaron en el clúster de GCP el 2026-12-18 ([documento técnico, sección 6](../README.md#6-corte-de-datos-con-escritor-único)).
- **Fecha:** 2026-12-17
- **Relacionado:** [ADR-007](ADR-007-servicios-extraidos-y-lenguajes.md), [ADR-008](ADR-008-relay-del-outbox-compartido.md), [ADR-010](ADR-010-topologia-del-cluster-y-servicios-con-estado.md), [ADR-011](ADR-011-fachada-envoy-por-metodo.md). Diagrama: [strangler-fig.drawio](../diagramas/fase2/strangler-fig.drawio) ([imagen](../diagramas/fase2/strangler-fig.png)).

## Contexto

El [ADR-007](ADR-007-servicios-extraidos-y-lenguajes.md) saca Inventario y Pagos del monolito y les da una base propia. Hoy los dos son esquemas (`inventario` y `pagos`) dentro de la base `ticketera`, que es la del monolito. Hay que decidir dónde vive la base de cada servicio y cómo pasan los datos sin vender un asiento dos veces ni cobrar dos veces una orden, mientras el monolito sigue atendiendo.

Dos reglas de negocio mandan en esta decisión. La reserva de un asiento se protege con una actualización condicional y restricciones únicas ([ADR-002](ADR-002-estrategia-contra-sobreventa.md)), y el cobro es único por orden gracias a `UNIQUE (orden_id)` en la tabla de pagos.

## Factores de decisión

1. **Un solo escritor por tabla en todo momento.** Dos escritores sobre los mismos asientos o pagos son sobreventa o cobros repetidos.
2. **No perder ni repetir eventos.** El `eventId` es el `id` de la fila de la Outbox ([ADR-008](ADR-008-relay-del-outbox-compartido.md)).
3. **Una pausa de escrituras corta.**
4. **Poder volver atrás** sin perder los datos que el servicio ya escribió.
5. **Aislar las credenciales:** un servicio no debe poder leer las tablas de otro.
6. **La capacidad del clúster.** Con 8 vCPU no sobra para una instancia de PostgreSQL por servicio ([ADR-010](ADR-010-topologia-del-cluster-y-servicios-con-estado.md)).

## Alternativas consideradas

### Dónde vive la base de cada servicio

| Alternativa | A favor | En contra |
|---|---|---|
| A. Dejar los esquemas dentro de la base `ticketera` | No hay nada que migrar | El servicio usaría el rol del monolito y podría leer sus tablas. No es una base propia |
| **B. Base y rol propios dentro de la misma instancia de PostgreSQL** | Aísla las credenciales sin instancias nuevas y entra en la capacidad del clúster | La instancia sigue siendo un punto único de falla |
| C. Una instancia de PostgreSQL por servicio | Aislamiento total | Más CPU y memoria de las que hay. Queda como plan B si el tutor la exige (ADR-010) |

### Cómo pasan los datos

| Alternativa | A favor | En contra |
|---|---|---|
| A. Replicación continua o doble escritura | Casi sin pausa | Dos escritores a la vez y conflictos que resolver, para un cambio que se hace una sola vez |
| **B. Copia única con el origen congelado** | Un solo escritor; se comprueba comparando las dos bases; se puede volver atrás | Hay una pausa de escrituras |
| C. Empezar vacío y sembrar | Es lo más simple | Se pierden las reservas, las órdenes y los pagos que ya existen. Sirve solo para un entorno nuevo |

## Decisión

Cada servicio usa una **base y un rol propios** en la misma instancia de PostgreSQL, y los datos pasan con una **copia única con el origen congelado** (las alternativas B de las dos tablas).

### Quién tiene qué

| Dueño | Base | Rol | Esquema | Tablas |
|---|---|---|---|---|
| Monolito | `ticketera` | `monolito` | `catalogo`, `ordenes`, `notificaciones`, y `inventario` y `pagos` hasta su corte | las de cada módulo |
| Inventario | `inventario` | `inventario` | `inventario` | `asientos_evento`, `reservas`, `outbox` |
| Pagos | `pagos` | `pagos` | `pagos` | `pagos`, `outbox` |

Keycloak también tiene su base y su rol. Las bases las crea [crear-bases.sh](../../infra/datos/postgres/crear-bases.sh): el permiso `CONNECT` se le quita a `PUBLIC`, así que cada rol solo entra a su base, y ningún rol tiene privilegios especiales. Los esquemas los crea el mismo script y no Flyway, por eso la migración de cada servicio corre con un rol que no puede crear esquemas. Las tablas se copian con las mismas columnas, restricciones e identificadores.

**Por qué no se comparte la base con el monolito.** Si el servicio y el monolito usaran la misma base, el monolito podría seguir leyendo las tablas de Inventario o de Pagos y el servicio dejaría de ser el único dueño. Con base propia, un monolito configurado en `grpc` no migra ni lee esos esquemas y arranca aunque no tenga permisos sobre ellos. Además cada proceso publica solo la Outbox de su propia base, que es lo que supone el ADR-008.

### Cómo se migran los datos

| Tema | Inventario | Pagos |
|---|---|---|
| Esquema en la base nueva | Flyway, en un Job de Helm antes de instalar o actualizar, con la misma imagen y el argumento `migrar` | Migración incluida en el servicio, que se aplica al arrancar con un candado para que dos réplicas no migren a la vez |
| Cómo se congela el origen | Un disparador `pausa_del_corte` en `asientos_evento` y `reservas` rechaza insertar, modificar, borrar y vaciar. La Outbox queda libre para que el publicador la pueda marcar | Un disparador en `pagos.pagos`. Crearlo espera a los cobros en curso, así que entran en la copia |
| Cómo se copia | Un volcado de las tres tablas que se carga en una sola transacción. Se niega si el destino tiene filas, salvo con `--vaciar` y una confirmación | Un volcado de las dos tablas en una sola transacción. Se niega y no cambia nada si el destino tiene un pago que el origen no conoce o uno más reciente |
| Comprobación | `equivalencia.sql`: conteos por estado y suma `md5` por tabla, en las dos bases, y se comparan con `diff` | `equivalencia.sql`: conteos y dinero por estado y `md5` de cada tabla. De los eventos compara el contenido, no si ya se enviaron |
| Venta durante el corte | **`ReservarAsiento` se pausa** en la fachada con el destino `rechazar` y Envoy responde `UNAVAILABLE` | **La venta no se detiene.** Solo se congelan los cobros: las órdenes esperan en `PENDIENTE_PAGO` y la Saga vuelve a pedir el cobro cada segundo |
| Outbox | Se espera a que no queden filas publicables y se copia completa, también las abandonadas, con su `id` | No se espera. Se copia con su `id`, y si la publican los dos procesos los consumidores descartan la segunda por `eventId` |

La diferencia en la venta tiene una razón. `ReservarAsiento` es el camino caliente y una escritura perdida es una sobreventa, así que se pausa. Un cobro se puede repetir sin riesgo por el `UNIQUE (orden_id)`, así que Pagos puede seguir. Para Pagos el límite de la ventana es la reserva, que dura 10 minutos.

**Orden del corte de Inventario:**

1. Se pausa `ReservarAsiento` en la fachada.
2. Se congelan las escrituras de la base vieja con el disparador y se espera a que la Outbox quede sin filas publicables.
3. El monolito pasa a `ticketera.inventario.destino=grpc`.
4. Se copian los datos y se comparan con `equivalencia.sql`. Las dos salidas tienen que ser iguales.
5. Se arranca el servicio.
6. Se mueven las rutas `ObtenerDisponibilidad` y `ReservarAsiento` de la fachada al servicio, y eso quita la pausa.
7. Se le quitan al monolito los permisos sobre el esquema viejo.

**Orden del corte de Pagos:** se ensaya la copia con el servicio apagado; después se congelan los cobros con el disparador, se repite la copia y la comparación, se enciende Pagos, el monolito pasa a `ticketera.pagos.destino=grpc` y al final se le quitan los permisos sobre el esquema viejo.

**Un solo escritor.** Antes del corte escribe el monolito y después escribe el servicio. No hay replicación continua ni doble escritura. Al final `corte.sh <esquema> revocar` pasa el esquema viejo al administrador y le quita el acceso al monolito, y `restaurar` se lo devuelve. Como la copia conserva el `id` de cada fila de la Outbox, un evento reenviado se sigue reconociendo por su `eventId`.

**Vuelta atrás**, igual en los dos servicios:

- **A. Antes de que el servicio escriba:** se quita el disparador, el monolito vuelve a `en-proceso` y la ruta de la fachada vuelve al monolito.
- **B. Después de que el servicio escribió:** hay que devolver los datos, o el monolito podría vender dos veces un asiento o repetir un cobro. Se pausa de nuevo (en Inventario, `ReservarAsiento`; en Pagos, se apaga el servicio), se restauran los permisos si ya se quitaron, se invierten las conexiones, se copia de la base nueva a la vieja y se compara. Después el monolito vuelve a `en-proceso`.

El detalle de comandos está en los README del corte: [de la plataforma](../../infra/datos/postgres/corte/README.md), [de Inventario](../../servicios/inventario/corte/README.md) y [de Pagos](../../servicios/pagos/corte/README.md).

## Consecuencias

- **Positivas:**
  - Cada servicio tiene sus credenciales y nadie más lee sus tablas.
  - Antes de que el servicio escriba, volver atrás es quitar un disparador. Después, se pueden devolver los datos sin perderlos.
  - Los dos servicios siguen el mismo procedimiento, con una sola diferencia justificada: si se pausa la venta o no.
  - Cada servicio publica su propia Outbox ([ADR-008](ADR-008-relay-del-outbox-compartido.md)).
- **Negativas:**
  - **La consistencia pasa a ser por eventos.** Ya no hay `JOIN` entre las tablas de Órdenes, Inventario y Pagos. Órdenes pregunta por gRPC (`ObtenerReservaVigente`, `ConsultarPago`) o espera un evento, y por un momento puede ver datos que ya cambiaron.
  - Con una sola instancia de PostgreSQL, si se cae, se caen todas las bases ([ADR-010](ADR-010-topologia-del-cluster-y-servicios-con-estado.md)). No hay respaldo continuo, solo un `pg_dump` antes de cada corte.
  - La vuelta atrás B solo existe mientras el monolito conserve el código en proceso y las dos bases tengan el mismo esquema.
  - La `V1` de Flyway del servicio de Inventario y la del monolito tienen checksums distintos: el modo `migrar` nunca se debe apuntar a la base del monolito.

## Seguimiento

- **Sin medir:** cuánto dura la pausa de `ReservarAsiento` en Inventario. Las reservas que vencen durante la pausa las expira el servicio al arrancar, así que un pago aprobado sobre una de ellas termina revertido. Falta confirmar con el tutor que una pausa corta es aceptable.
- **Probado en el clúster:** los cortes de Inventario y de Pagos se hicieron en el clúster de GCP el 2026-12-18, con el monolito real e incluido `revocar`. La compra posterior dejó un solo pago y un solo boleto ([evidencia](../evidencias/flujo/flujo-gcp-20261218T231434Z.txt)). Antes, el de Pagos se había ensayado el 2026-12-16 en un clúster local de un nodo con 5000 pagos: pausar, copiar y comparar tardó 0,6 s.
- **Sin probar:** el modo `sembrar` de Inventario desde el jar empaquetado y como Job, y el regreso a `en-proceso` en una base que nunca tuvo las tablas.
- Si el tutor exige una instancia de PostgreSQL por servicio, se crea una con los mismos nombres de Secret y este ADR se revisa.
