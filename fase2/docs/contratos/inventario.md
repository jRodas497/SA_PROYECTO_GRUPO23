# Contrato de Inventario (Fase 2)

- **Estado:** borrador. Describe el diseño del servicio; en el código, Inventario sigue dentro del monolito.
- **Base:** el módulo `ticketera.inventario` de la Fase 1 y [inventario.proto](../../proto/inventario.proto).
- **Relacionados:** [ADR-002](../adr/ADR-002-estrategia-contra-sobreventa.md), [ADR-007](../adr/ADR-007-servicios-extraidos-y-lenguajes.md), [ADR-008](../adr/ADR-008-relay-del-outbox-compartido.md) y [saga.md](saga.md).

## 1. Qué cambia y qué no

Inventario pasa a ser un servicio propio en Java 21 y Spring Boot (`fase2/servicios/inventario/`), con su base y con dos o más réplicas.

| Tema | Fase 1 | Fase 2 |
|---|---|---|
| Disponibilidad y reserva | gRPC en el monolito | Mismos métodos, atendidos por el servicio |
| `obtenerVigente`, `confirmar`, `liberar` | llamadas en proceso de Órdenes (`GestionReservas`) | gRPC interno |
| Datos | esquema `inventario` en la base del monolito | esquema `inventario` en una base propia |
| Eventos | publicador del monolito | publicador propio con el mismo código (ADR-008) |

No cambian `inventario.proto`, los esquemas Avro ni las reglas contra la sobreventa del ADR-002. Redis no participa en ellas.

## 2. Métodos públicos

Se conservan los dos métodos de `ticketera.v1.InventarioService`. La fachada los envía al servicio nuevo; `CatalogoService` y `OrdenesService` siguen en el monolito.

| Método | Roles | Petición | Respuesta |
|---|---|---|---|
| `ObtenerDisponibilidad` | `comprador`, `organizador-staff`, `administrador` | `evento_id` | todos los asientos del evento: `asiento_id`, `zona_id`, `fila`, `numero`, `estado` |
| `ReservarAsiento` | `comprador` | `evento_id`, `asiento_id`, `request_id` | `reserva_id`, `expires_at`, `estado` |

El comprador es el `sub` del token; no viaja en la petición. Un evento sin asientos devuelve una lista vacía.

| Código gRPC | Razón | Cuándo |
|---|---|---|
| `UNAUTHENTICATED` | `TOKEN_INVALIDO` | falta el token o no es válido |
| `PERMISSION_DENIED` | `PERMISO_DENEGADO` | el rol no puede usar el método |
| `INVALID_ARGUMENT` | `ARGUMENTO_INVALIDO` | un campo vacío o de más de 128 caracteres, o un `request_id` ya usado para otro asiento |
| `NOT_FOUND` | `NO_ENCONTRADO` | el evento no tiene ese asiento |
| `FAILED_PRECONDITION` | `ASIENTO_NO_DISPONIBLE` | otra solicitud ganó el asiento |
| `RESOURCE_EXHAUSTED` | `INVENTARIO_SATURADO` (propuesta) | la entrada está saturada |
| `INTERNAL` | `ERROR_INTERNO` | falla inesperada |

Las razones van en `ErrorInfo`, con dominio `ticketera.v1`, como hoy.

## 3. Operaciones internas

Son las tres que hoy usa Órdenes por el puerto `ReservasDeInventario`. Van en un servicio aparte, `InventarioInternoService`, definido en `inventario_interno.proto`, para no tocar `inventario.proto`.

```proto
syntax = "proto3";

package ticketera.v1;

import "google/protobuf/timestamp.proto";

option java_multiple_files = true;

// InventarioInternoService expone las operaciones sobre una reserva que usa la Saga de Órdenes
service InventarioInternoService {
  // ObtenerReservaVigente devuelve una reserva activa y sin vencer de un comprador
  rpc ObtenerReservaVigente(ObtenerReservaVigenteRequest) returns (ObtenerReservaVigenteResponse);
  // ConfirmarReserva vende el asiento de una reserva vigente a una orden
  rpc ConfirmarReserva(ConfirmarReservaRequest) returns (ConfirmarReservaResponse);
  // LiberarReserva deja libre el asiento de una reserva que no se vendió
  rpc LiberarReserva(LiberarReservaRequest) returns (LiberarReservaResponse);
}

// ObtenerReservaVigenteRequest identifica la reserva y el comprador que debe ser su dueño
message ObtenerReservaVigenteRequest {
  string reserva_id = 1;
  string comprador_id = 2;
}

// ObtenerReservaVigenteResponse lleva los datos que Órdenes necesita para crear la orden
message ObtenerReservaVigenteResponse {
  string reserva_id = 1;
  string evento_id = 2;
  string asiento_id = 3;
  string zona_id = 4;
  google.protobuf.Timestamp expires_at = 5;
}

// ConfirmarReservaRequest identifica la reserva y la orden que la compra
message ConfirmarReservaRequest {
  string reserva_id = 1;
  string orden_id = 2;
}

// ConfirmarReservaResponse dice si el asiento quedó vendido a esa orden
message ConfirmarReservaResponse {
  ResultadoConfirmacion resultado = 1;
}

// LiberarReservaRequest identifica la reserva que se libera
message LiberarReservaRequest {
  string reserva_id = 1;
}

// LiberarReservaResponse dice si la llamada liberó el asiento o si ya estaba libre
message LiberarReservaResponse {
  ResultadoLiberacion resultado = 1;
}

// ResultadoConfirmacion enumera las respuestas de una confirmación
enum ResultadoConfirmacion {
  // RESULTADO_CONFIRMACION_NO_ESPECIFICADO es el valor por defecto y no se usa en respuestas
  RESULTADO_CONFIRMACION_NO_ESPECIFICADO = 0;
  // RESULTADO_CONFIRMACION_CONFIRMADA indica que el asiento está vendido a la orden pedida
  RESULTADO_CONFIRMACION_CONFIRMADA = 1;
  // RESULTADO_CONFIRMACION_NO_VIGENTE indica que la reserva ya no se puede vender a esa orden
  RESULTADO_CONFIRMACION_NO_VIGENTE = 2;
}

// ResultadoLiberacion enumera las respuestas de una liberación
enum ResultadoLiberacion {
  // RESULTADO_LIBERACION_NO_ESPECIFICADO es el valor por defecto y no se usa en respuestas
  RESULTADO_LIBERACION_NO_ESPECIFICADO = 0;
  // RESULTADO_LIBERACION_LIBERADA indica que esta llamada liberó el asiento
  RESULTADO_LIBERACION_LIBERADA = 1;
  // RESULTADO_LIBERACION_YA_LIBRE indica que la reserva ya estaba liberada o vencida
  RESULTADO_LIBERACION_YA_LIBRE = 2;
}
```

### Idempotencia y errores

| Operación | Clave de idempotencia | Repetirla | Errores |
|---|---|---|---|
| `ReservarAsiento` (pública) | `(comprador_id, request_id)` | devuelve la misma reserva, sea cual sea su estado | los de la sección 2 |
| `ObtenerReservaVigente` | solo lee | se puede repetir | `INVALID_ARGUMENT`; `NOT_FOUND NO_ENCONTRADO` si no existe o es de otro comprador; `FAILED_PRECONDITION RESERVA_NO_VIGENTE` |
| `ConfirmarReserva` | `(reserva_id, orden_id)` | con la misma orden responde `CONFIRMADA` | `INVALID_ARGUMENT`; `NOT_FOUND`; `INTERNAL TRANSICION_INVALIDA` si el asiento no apunta a la reserva |
| `LiberarReserva` | `reserva_id` | la segunda vez responde `YA_LIBRE` | `INVALID_ARGUMENT`; `NOT_FOUND`; `INTERNAL TRANSICION_INVALIDA` si la reserva ya está vendida |

`NO_VIGENTE` y `YA_LIBRE` son respuestas normales, no errores. `ConfirmarReserva` responde `NO_VIGENTE` si la reserva venció, se liberó o está confirmada para otra orden. `LiberarReserva` sobre una reserva activa ya vencida la marca `LIBERADA` y no publica `ReservaExpirada`.

Si la base no responde, el servicio debe contestar `UNAVAILABLE` con razón `BASE_NO_DISPONIBLE`, la misma que usa Pagos, y no `INTERNAL`, para que se sepa que vale la pena reintentar (propuesta; hoy todo lo inesperado sale como `INTERNAL`).

## 4. Puerto interno y control de acceso

Las llamadas de la Saga salen de procesos periódicos y del consumidor de Kafka, donde no hay ningún usuario ni token.

| Opción | A favor | En contra |
|---|---|---|
| Mismo puerto, sin exigir JWT a estos métodos | un solo puerto | quien llegue al puerto público podría confirmar o liberar reservas. Se descarta |
| **Puerto interno aparte, sin JWT, con NetworkPolicy** | no hay que cambiar Keycloak y la separación es clara | la protección depende de la red |
| Token de servicio (*client credentials*) | la identidad se comprueba en cada llamada | hay que cambiar el realm y que el monolito pida y renueve tokens |

Se recomienda el **puerto interno aparte**:

- El puerto público atiende `InventarioService` y la salud, con la validación de JWT de siempre.
- El puerto interno atiende solo `InventarioInternoService`. Una NetworkPolicy deja entrar únicamente a los pods del monolito, y la fachada no lo publica.
- El puerto interno también necesita el interceptor de correlación.
- En local con Docker Compose no hay NetworkPolicy: el puerto interno no se publica en el equipo.

`ObtenerReservaVigente` recibe `comprador_id` en la petición: Inventario confía en que Órdenes ya validó el token. Esa confianza es la razón para no exponer el puerto.

El segundo servidor se levanta por configuración de spring-grpc si lo permite y, si no, como un servidor aparte con `grpc-java`. Queda por verificar en el clúster que las NetworkPolicy se apliquen.

## 5. Estados y reserva de 10 minutos

| Asiento | Significado |
|---|---|
| `DISPONIBLE` | no apunta a ninguna reserva |
| `RESERVADO` | apunta a una reserva activa |
| `VENDIDO` | apunta a una reserva confirmada |

| Reserva | Llega desde | Cómo |
|---|---|---|
| `ACTIVA` | nueva | `ReservarAsiento`; el asiento pasa a `RESERVADO` |
| `CONFIRMADA` | `ACTIVA` y sin vencer | `ConfirmarReserva`; el asiento pasa a `VENDIDO` |
| `LIBERADA` | `ACTIVA` | `LiberarReserva`; el asiento vuelve a `DISPONIBLE` |
| `EXPIRADA` | `ACTIVA` y vencida | el proceso de expiración; el asiento vuelve a `DISPONIBLE` |

La reserva dura **10 minutos**. Cada cambio es un `UPDATE` condicionado al estado anterior, así que entre dos réplicas solo una lo logra. El índice único `una_reserva_viva_por_asiento` sigue como segunda barrera.

## 6. Expiración con varias réplicas

Cada réplica revisa las reservas vencidas cada 15 s, en lotes de 100. Todas pueden encontrar la misma, pero el `UPDATE` de expiración solo afecta una vez la fila, y la misma transacción libera el asiento y guarda `ReservaExpirada`. No hace falta elegir un líder.

**Defecto a corregir en el servicio.** Hoy `ExpirarReservas` no separa los errores por reserva: si una falla, corta el lote y las que vienen después no se procesan, y como se ordenan por vencimiento, la misma vuelve a quedar primera. Cada reserva debe tener su propio manejo de error, de modo que una falla quede en el registro y el lote siga. Las que fallen siempre seguirán ocupando lugar en el lote, así que conviene avisar cuando una se repite.

**La hora del vencimiento la pone la aplicación**, como en la Fase 1. Con varias réplicas, un desfase entre sus relojes puede mover unos segundos el límite de los 10 minutos. No rompe la exclusión entre confirmar y expirar, porque las dos son `UPDATE` condicionados al estado de la reserva y solo una cambia la fila. Pasar a la hora de la base queda en el seguimiento (sección 16).

## 7. Identificadores

| Identificador | Quién lo crea | Notas |
|---|---|---|
| `evento_id`, `zona_id` | Catálogo | Inventario guarda una copia como texto |
| `asiento_id` | Catálogo | derivado de `lugar\|zona\|sección\|fila\|número` con `md5`; se repite entre eventos del mismo lugar, así que la clave es `(evento_id, asiento_id)` |
| `reserva_id` | Inventario | UUID; es la clave Kafka y la referencia de la orden |
| `comprador_id` | Keycloak | `sub` del JWT |
| `request_id` | el cliente | hasta 128 caracteres |
| `orden_id` | Órdenes | llega en `ConfirmarReserva` |
| `eventId` | Inventario | es el `id` de la fila de la outbox |
| `x-correlation-id` | el cliente o el primer servicio | metadato gRPC y header Kafka; `[A-Za-z0-9_:-]{1,64}` |

## 8. Eventos

Sin cambios de esquema. La clave de los dos es `reservaId`.

| Evento | Tópico | Campos | Cuándo |
|---|---|---|---|
| [ReservaCreada](../../avro/ReservaCreada.avsc) | `reserva-creada` | `eventId`, `occurredAt`, `reservaId`, `eventoId`, `asientoId`, `zonaId`, `compradorId`, `expiresAt` | en la transacción de la reserva |
| [ReservaExpirada](../../avro/ReservaExpirada.avsc) | `reserva-expirada` | `eventId`, `occurredAt`, `reservaId`, `eventoId`, `asientoId`, `compradorId` | en la transacción de la expiración |

Confirmar y liberar no publican eventos. La entrega es al menos una vez y los consumidores descartan repetidos por `eventId`.

## 9. Datos propios y origen de los asientos

Pasan a la base nueva `inventario.asientos_evento`, `inventario.reservas` e `inventario.outbox`, con las mismas restricciones e índices de `V1__esquema_inventario.sql`. El servicio tiene además su propio historial de Flyway.

Después del corte, el monolito **no lee ni escribe las tablas** de Inventario: no atiende `InventarioService`, no expira reservas, no siembra asientos y su publicador ya no incluye ese esquema. Flyway del monolito seguirá revisando el historial de ese esquema hasta que se borre la copia en proceso.

Los asientos tienen dos orígenes:

1. **Copia desde el esquema actual**, para un sistema que ya tiene datos (sección 11).
2. **Siembra propia**, para un entorno nuevo. El servicio trae la lista de eventos, zonas y filas de los datos de ejemplo y calcula cada `asiento_id` con la misma fórmula, así que salen los mismos valores que en Catálogo: 72 asientos por evento (12 de Palco, 30 de Platea y 30 de General). Inserta con `ON CONFLICT DO NOTHING`, de modo que nunca cambia un asiento que ya existe.

Inventario no llama a Catálogo ni lee sus tablas. La contra es que la distribución del estadio queda escrita en dos lugares: si Catálogo agrega un evento o cambia zonas, hay que actualizar también la siembra.

### Evento de venta flash (propuesta)

Para las pruebas de carga hace falta un evento con **1,000 asientos**, que se siembra aparte de los datos de ejemplo. La propuesta es un script reproducible con identificadores fijos, que calcula cada `asiento_id` con la misma fórmula de `md5`, no lee Catálogo e inserta con `ON CONFLICT DO NOTHING`, así que repetirlo no duplica ni libera nada. Los valores son propuestos: evento `f0000000-0000-4000-8000-000000000001`, zona `…0002`, lugar `…0003`, sección `F`, 20 filas de 50 asientos.

```sql
INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)
SELECT 'f0000000-0000-4000-8000-000000000001',
       md5(concat_ws('|', 'f0000000-0000-4000-8000-000000000003', 'f0000000-0000-4000-8000-000000000002',
                     'F', f.fila, n.numero))::uuid::text,
       'f0000000-0000-4000-8000-000000000002', 'F', f.fila::text, n.numero
FROM generate_series(1, 20) AS f (fila)
CROSS JOIN generate_series(1, 50) AS n (numero)
ON CONFLICT (evento_id, asiento_id) DO NOTHING;
```

Después de la prueba se audita que no hubo sobreventa. Los vendidos no pueden pasar de 1,000 y tienen que ser tantos como las reservas confirmadas, y la segunda consulta no debe devolver filas.

```sql
SELECT count(*) AS asientos,
       count(*) FILTER (WHERE estado = 'VENDIDO') AS vendidos,
       (SELECT count(*) FROM inventario.reservas
        WHERE evento_id = 'f0000000-0000-4000-8000-000000000001' AND estado = 'CONFIRMADA') AS confirmadas
FROM inventario.asientos_evento
WHERE evento_id = 'f0000000-0000-4000-8000-000000000001';

SELECT asiento_id, count(*) AS reservas_confirmadas
FROM inventario.reservas
WHERE evento_id = 'f0000000-0000-4000-8000-000000000001' AND estado = 'CONFIRMADA'
GROUP BY asiento_id
HAVING count(*) > 1;
```

Con esta siembra se puede reservar, pero **no completar la compra**: Órdenes pide el precio a Catálogo, y `CrearOrden` falla si no hay precio para ese evento y esa zona. Para probar compras completas, el evento y su precio tienen que existir también en Catálogo.

## 10. Qué espera el servicio de la plataforma

| Elemento | Detalle |
|---|---|
| Base lógica propia | con el esquema `inventario` creado antes de migrar (ver Migraciones) |
| Usuario propio | sin permisos sobre las bases de otros servicios |
| Credenciales | en un Secret, entregadas como `POSTGRES_HOST`, `POSTGRES_PUERTO`, `POSTGRES_BASE`, `POSTGRES_USUARIO` y `POSTGRES_CONTRASENA` |
| Kafka y Schema Registry | `TICKETERA_EVENTOS_SERVIDORES`, `TICKETERA_EVENTOS_REGISTRO_URL`; los tópicos y esquemas ya existen |
| Keycloak | `TICKETERA_SEGURIDAD_EMISOR`, `TICKETERA_SEGURIDAD_JWKS_URI`, `TICKETERA_SEGURIDAD_AUDIENCIA` con la misma audiencia del monolito, `ticketera-monolito`; el realm no cambia |
| Puertos | uno público y uno interno (sección 4) |
| Salud | servicio de salud gRPC: liveness sin dependencias, readiness con la base |
| Réplicas | dos o más, con HPA |

**Migraciones.** Las tablas se crean antes de que arranque el servicio, con una ejecución aparte: un Job de Kubernetes, como hook de Helm `pre-install` y `pre-upgrade`, que solo corre Flyway y termina. El servicio no migra al arrancar.

- Ni la migración `V1` ni Flyway crean el esquema: `MigracionesPorModulo` usa `createSchemas(false)`. Hoy lo crea `infra/postgres/init/01-esquemas.sql` y, en las pruebas, una sentencia previa. El Job migra solo el módulo `inventario` (`db/migration/inventario`, con su historial en `inventario.flyway_schema_history`), así que la plataforma crea el esquema junto con la base y el usuario.
- El Job corre antes de que se creen los demás recursos del chart, así que la base y el Secret tienen que existir desde antes. [CONFIRMAR] cómo los entrega la plataforma.
- En `pre-upgrade` las réplicas anteriores siguen atendiendo, así que cada migración debe servir también para la versión que está corriendo.
- El Job usa la misma imagen del servicio, con una opción para migrar y salir, porque las migraciones ya van dentro del jar.
- `helm rollback` restaura los valores de la revisión elegida. Volver a la revisión instalada sin réplicas dejaría el servicio apagado, así que los despliegues y los rollback se hacen sobre revisiones posteriores al escalado.

**Balanceo.** gRPC mantiene conexiones largas, y con un `Service` común las llamadas pueden quedar siempre en el mismo pod. Propuesta, por medir en el clúster:

- Camino interno: un `Service` *headless* y la política `round_robin` en el cliente gRPC del monolito. Para que el cliente descubra las réplicas nuevas, el servidor puede limitar la edad de sus conexiones.
- Camino público: la fachada reparte **por petición**, no por conexión.

## 11. Migración y corte

### Sin sincronización continua

No se replican cambios entre las dos bases ni hay doble escritura. En todo momento los datos de Inventario tienen un solo dueño que escribe: el monolito antes del corte y el servicio nuevo, con sus réplicas, después. Antes de la copia definitiva, el disparador congela los asientos y las reservas de la base vieja, y su outbox deja de cambiar cuando el monolito reinicia sin ese esquema. Los ensayos de la copia solo leen la base vieja.

### La propiedad `ticketera.inventario.destino`

| Valor | Qué hace el monolito |
|---|---|
| `en-proceso` (por defecto) | todo como hoy |
| `grpc` | Órdenes llama a `InventarioInternoService`; el monolito apaga su `InventarioService`, la expiración, la siembra y la publicación del esquema `inventario` |

El código en proceso se queda en el monolito hasta que el corte esté validado y se borra al final. Así, mientras tanto, se puede volver atrás.

### Orden del corte

1. **Preparar.** Existen la base, el usuario y el Secret. El Job migra la base nueva. El servicio queda instalado **sin réplicas** y sin HPA, para que no arranque antes de tiempo. El chart tiene que permitir instalarlo así.
2. **Ensayar** la copia y la comprobación de equivalencia, sin detener nada. Se puede repetir las veces que haga falta.
3. **Pausar las escrituras.** La fachada rechaza `ReservarAsiento` con `UNAVAILABLE`. En la base vieja se agrega un disparador que impide insertar, modificar o borrar en `asientos_evento` y `reservas`, para que nada escriba por otro camino. La outbox queda fuera porque el publicador todavía tiene que marcarla. [CONFIRMAR con el tutor] que una pausa corta es aceptable.
4. **Vaciar la outbox.** Se espera a que no queden filas publicables en `inventario.outbox`; las abandonadas por error permanente no cuentan (consulta abajo).
5. **Reiniciar el monolito** con `destino=grpc`.
6. **Copiar.** En una sola transacción de la base nueva se vacían las tres tablas y se cargan en este orden: `asientos_evento`, `reservas`, `outbox`. La outbox va completa, también las filas abandonadas.
7. **Comprobar la equivalencia.** Si no coincide, se quita el disparador y se vuelve a `en-proceso`; todavía no se perdió nada.
8. **Arrancar Inventario**, enviar a él los métodos públicos desde la fachada, quitar la pausa y hacer una compra de prueba.

Filas publicables de la outbox. La condición es la misma de `PendientesJdbc`: el prefijo es `Error permanente: ` y el máximo por defecto son 20 intentos (si se cambió con `TICKETERA_EVENTOS_MAXIMO_INTENTOS`, la consulta usa ese número).

```sql
SELECT count(*) FROM inventario.outbox
WHERE publicado_en IS NULL
  AND (intentos < 20 OR ultimo_error IS NULL OR ultimo_error NOT LIKE 'Error permanente: %');
```

Si Kafka está caído y no se puede esperar, el corte sigue y esas filas las publica el servicio nuevo. Las abandonadas se copian con su `id` para no perder el rastro, y el publicador nuevo las sigue ignorando si usa el mismo `ticketera.eventos.maximo-intentos`. Si algo se publicara dos veces en la ventana del corte, los consumidores lo descartan por `eventId`.

La copia conserva **los mismos identificadores**: `reserva_id`, `asiento_id` y el `id` de cada fila de la outbox, que es su `eventId`. Las reservas `ACTIVA` mantienen su `expires_at`, sin reiniciar los 10 minutos, y las ventas pasan con su `orden_id`. El disparador no se copia, porque se cargan solo datos.

La copia se puede repetir porque vacía y vuelve a cargar, pero **solo es válida antes del paso 8**. Con el servicio en marcha, borraría reservas nuevas.

Las reservas que venzan durante la pausa las expira el servicio al arrancar. Por eso la pausa tiene que ser corta: un pago aprobado sobre una de ellas termina revertido.

### Comprobación de equivalencia

Se corre igual en la base vieja y en la nueva, y los resultados deben ser idénticos.

```sql
SET TIME ZONE 'UTC';

SELECT evento_id, estado, count(*) FROM inventario.asientos_evento GROUP BY 1, 2 ORDER BY 1, 2;
SELECT estado, count(*) FROM inventario.reservas GROUP BY 1 ORDER BY 1;
SELECT publicado_en IS NULL AS pendiente, count(*) FROM inventario.outbox GROUP BY 1 ORDER BY 1;

SELECT md5(string_agg(a::text, '|' ORDER BY a.evento_id, a.asiento_id)) FROM inventario.asientos_evento a;
SELECT md5(string_agg(r::text, '|' ORDER BY r.reserva_id)) FROM inventario.reservas r;
SELECT md5(string_agg(o::text, '|' ORDER BY o.id)) FROM inventario.outbox o;
```

Los conteos por estado dicen dónde está una diferencia; las sumas `md5` comparan fila por fila, incluidos los identificadores y `expires_at`.

## 12. Rollback

**Antes de arrancar Inventario:** se quita el disparador, se vuelve a `en-proceso` y se quita la pausa.

**Después de que Inventario recibió escrituras**, cambiar solo la propiedad no alcanza: el monolito no conocería las reservas ni las ventas nuevas y podría **vender dos veces el mismo asiento**. Hay que devolver los datos:

1. Pausar `ReservarAsiento` en la fachada.
2. Esperar a que la outbox de Inventario no tenga filas publicables y dejar el servicio sin réplicas.
3. En la base vieja, quitar el disparador, vaciar las tres tablas y cargarlas desde la nueva en una transacción. El historial de Flyway no se copia.
4. Comprobar la equivalencia.
5. Reiniciar el monolito con `en-proceso`, devolver la ruta en la fachada y quitar la pausa.

Las filas ya publicadas conservan `publicado_en`, así que no se vuelven a enviar. Este camino solo existe mientras el monolito tenga el código en proceso y mientras las dos bases tengan el mismo esquema.

## 13. Plazos, reintentos y carga

**Son propuestas para medir**, con los mismos puntos de partida que el [contrato de Pagos](pagos.md).

| Parámetro | Propuesta a medir |
|---|---|
| Plazo | `ConfirmarReserva` y `LiberarReserva`: 2 s. `ObtenerReservaVigente`: 1 s. Siempre dentro del plazo de la llamada que lo origina |
| Reintentos | 3 intentos, espera exponencial desde 100 ms, factor 2, jitter completo, tope 1 s |
| Qué se reintenta | solo estas operaciones, que son idempotentes, y solo ante `UNAVAILABLE`, `DEADLINE_EXCEEDED` o `RESOURCE_EXHAUSTED` |
| Qué no se reintenta | `INVALID_ARGUMENT`, `NOT_FOUND`, `FAILED_PRECONDITION`, `INTERNAL` |
| Circuit breaker de Inventario | ventana de 20 llamadas; abre con 50 % de fallas o de llamadas de más de 1 s; queda abierto 10 s y prueba con 3 |
| Bulkhead | 10 llamadas simultáneas a Inventario por réplica del monolito, aparte del de Pagos |

**Backpressure.** En la entrada pública, el servicio limita cuántas solicitudes atiende a la vez y rechaza el exceso con `RESOURCE_EXHAUSTED` antes de tocar la base (propuesta; el límite se ajusta con pruebas de carga). El cliente puede reintentar con espera y el mismo `request_id`. Quien pierde un asiento sigue recibiendo `FAILED_PRECONDITION`, que no se reintenta. El puerto interno tiene su propio límite, para que una venta flash no deje sin atención a las compras que ya están en curso.

## 14. Pruebas

- La concurrencia de 200 solicitudes por un asiento, repetida contra dos réplicas.
- Dos réplicas expirando a la vez: un solo `ReservaExpirada` por reserva.
- Una reserva que falla al expirar no detiene a las demás.
- La copia y la comprobación de equivalencia sobre datos con los cuatro estados de reserva y filas pendientes en la outbox.
- El rollback después de haber reservado y vendido en el servicio nuevo.

## 15. Por confirmar

- Cómo entrega la plataforma la base y el Secret antes del Job de migración (sección 10).
- La pausa de escrituras durante el corte, con el tutor, y cuánto dura (sección 11).
- La tecnología de la fachada y cómo pausa un método.

Por medir o verificar en el clúster: que se apliquen las NetworkPolicy, el balanceo de gRPC (`Service` *headless* con `round_robin` en el camino interno y reparto por petición en la fachada), los valores de la sección 13 y el límite de entrada.

## 16. Seguimiento

- Evaluar usar la hora de PostgreSQL como única fuente del vencimiento, si el desfase entre réplicas llega a notarse. Las pruebas que hoy adelantan un reloj falso tendrían que ajustarse.
