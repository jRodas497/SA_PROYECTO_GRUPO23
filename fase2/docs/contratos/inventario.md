# Contrato de Inventario (Fase 2)

- **Estado:** borrador. El servicio ya está en `fase2/servicios/inventario/` y el monolito puede usarlo con `ticketera.inventario.destino=grpc`, pero por defecto Inventario sigue dentro del monolito. Los scripts del corte y la siembra propia (modo `sembrar`) solo se han corrido en pruebas. Del lado del monolito ya están los reintentos, el circuit breaker y el límite de llamadas simultáneas (sección 13). El servicio también limita las llamadas simultáneas de cada uno de sus dos puertos y responde `INVENTARIO_SATURADO` cuando se llena el límite o se agota el pool de la base. Los valores por defecto de todos esos límites todavía no se midieron con carga.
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
| `RESOURCE_EXHAUSTED` | `INVENTARIO_SATURADO` | el puerto ya atiende su máximo de llamadas simultáneas, o el pool de conexiones no entregó una a tiempo |
| `UNAVAILABLE` | `BASE_NO_DISPONIBLE` | la base de datos no responde (sección 3) |
| `INTERNAL` | `ERROR_INTERNO` | falla inesperada |

Las razones van en `ErrorInfo`, con dominio `ticketera.v1`, como hoy.

`INVENTARIO_SATURADO` sale de dos lugares:

- **El límite de llamadas simultáneas.** Cada puerto cuenta las llamadas que tiene en curso y, si ya está en el máximo, rechaza la siguiente de inmediato, sin esperar ni hacer cola y antes de tocar la base. La salud de gRPC no cuenta ni se rechaza.
- **El pool de conexiones.** Si se agota la espera de una conexión (1 s por defecto) y la base no está caída, la respuesta es la misma. Antes era `INTERNAL`.

**Comportamiento conocido:** el límite corre antes que la seguridad. Con el puerto público lleno, una llamada sin token recibe `RESOURCE_EXHAUSTED` y no `UNAUTHENTICATED`; cuando hay lugar, esa misma llamada sí recibe `UNAUTHENTICATED`. Lo mismo pasa en la entrada del monolito (sección 13).

## 3. Operaciones internas

Son las tres que hoy usa Órdenes por el puerto `ReservasDeInventario`. Van en un servicio aparte, `InventarioInternoService`, definido en [inventario_interno.proto](../../proto/inventario_interno.proto), para no tocar `inventario.proto`.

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

Si la base no responde, el servicio contesta en los dos puertos `UNAVAILABLE` con razón `BASE_NO_DISPONIBLE`, la misma que usa Pagos, para que se sepa que vale la pena reintentar. Lo decide mirando la causa de la falla: conexión rechazada o un `SQLState` que empieza con `08` o `57P`. Que se agote la espera de una conexión del pool no cuenta, porque un pool lleno no es una base caída, y sale como `RESOURCE_EXHAUSTED` con razón `INVENTARIO_SATURADO` en los dos puertos (sección 2). Si entre las causas de la falla también hay una base caída, manda la base caída y sale `UNAVAILABLE`. Cualquier otra falla sigue siendo `INTERNAL`. El monolito, mientras atiende Inventario en su proceso, sigue respondiendo `INTERNAL`.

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
- El puerto interno también necesita el interceptor de correlación y el de métricas (ver Métricas, en la sección 10), y su propio límite de llamadas simultáneas, con un contador aparte del público (sección 13). Del más externo al más interno van métricas, correlación, límite y servicio.
- El puerto interno no publica el servicio de salud.
- En local con Docker Compose no hay NetworkPolicy: el puerto interno no se publica en el equipo.

`ObtenerReservaVigente` recibe `comprador_id` en la petición: Inventario confía en que Órdenes ya validó el token. Esa confianza es la razón para no exponer el puerto.

El puerto interno se levanta aparte con `grpc-java`, en la clase `ServidorInterno`, porque spring-grpc levanta un solo servidor y publica en él todo `BindableService`. Queda por verificar en el clúster que las NetworkPolicy se apliquen.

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

**Defecto corregido en el servicio.** En el monolito `ExpirarReservas` no separa los errores por reserva: si una falla, corta el lote y las que vienen después no se procesan, y como se ordenan por vencimiento, la misma vuelve a quedar primera. En el servicio cada reserva tiene su propio manejo de error: la falla queda en el registro y el lote sigue. Las que fallan siempre siguen ocupando lugar en el lote, así que desde el segundo ciclo seguido con la misma reserva se escribe un aviso. Esa cuenta vive en la memoria de cada réplica.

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

Después del corte, el monolito **no lee ni escribe las tablas** de Inventario: no atiende `InventarioService`, no expira reservas, no siembra asientos y su publicador ya no incluye ese esquema. Tampoco lo migra: con `destino=grpc` arranca aunque el esquema `inventario` no exista o no tenga permisos sobre él, y no lo crea. Por eso se le pueden quitar esos permisos.

Los asientos tienen dos orígenes:

1. **Copia desde el esquema actual**, para un sistema que ya tiene datos (sección 11).
2. **Siembra propia**, con el modo `sembrar` del servicio.

### El modo `sembrar`

```bash
java -jar ticketera-inventario-0.1.0-SNAPSHOT.jar sembrar
```

Usa las mismas variables `POSTGRES_*` que `migrar`, crea los asientos que falten y termina con 0 si salió bien y con 1 si falló. No migra, no abre puertos ni arranca tareas, así que las tablas tienen que existir. Inserta con `ON CONFLICT DO NOTHING`: repetirlo no duplica nada ni cambia un asiento reservado o vendido. Las pruebas ejecutan la clase principal; desde el jar empaquetado y como Job en el clúster no se probó [CONFIRMAR].

La lista de eventos está dentro del servicio, en `DistribucionDeEventos`, con los mismos ids que Catálogo:

| Evento | Id | Lugar | Asientos |
|---|---|---|---|
| Concierto de Apertura | `28034012-fc1d-45dd-b034-1b324758f0dc` | Estadio Central | 72 |
| Clásico Nacional | `723300cc-f860-46f3-a9d1-5ea9b7984ad2` | Estadio Central | 72 |
| Festival de Verano | `1c23c8a2-4555-4afe-84c0-bfdba7d0b67f` | Estadio Central | 72 |
| Final del Campeonato | `96c49eac-1aa8-4494-b853-af2c516d5aad` | Estadio Mayor | 1,000 |

Son **1,216 asientos**: tres eventos de 72 (12 de Palco, 30 de Platea y 30 de General) y la final de 1,000 (100 de Palco, 300 de Platea y 600 de General).

### Orden respecto del corte

- **Sistema con datos:** primero el corte (sección 11) y después `sembrar`, una vez comprobada la equivalencia (paso 7). Si se siembra antes, el destino ya tiene filas y `copiar_inventario.sh` se niega a copiar.
- **Entorno nuevo:** `migrar` y después `sembrar`.

### Un evento nuevo

Inventario no llama a Catálogo ni lee sus tablas, así que la distribución queda escrita en dos lugares. Un evento nuevo de Catálogo **también hay que agregarlo a `DistribucionDeEventos`** y volver a correr `sembrar`; si no, con `destino=grpc` queda sin asientos. `IdsDeCatalogoTest` compara lo que siembra el servicio con las migraciones de Catálogo y falla si se separan. Solo ve los eventos que entran por migración.

### Evento de venta flash

Es la Final del Campeonato: 1,000 asientos, creada en Catálogo por la migración `V3` con su lugar, sus zonas y sus precios. Como existe en Catálogo con precio, Órdenes puede cobrarla. El recorrido completo, con la reserva en el servicio y el monolito en `grpc`, no se probó [CONFIRMAR].

Para revisar que no hubo sobreventa están la [auditoría de Inventario](../../servicios/inventario/auditoria/README.md) y la [auditoría de Órdenes](../../monolito/auditoria/README.md).

## 10. Qué espera el servicio de la plataforma

| Elemento | Detalle |
|---|---|
| Base lógica propia | con el esquema `inventario` creado antes de migrar (ver Migraciones) |
| Usuario propio | sin permisos sobre las bases de otros servicios |
| Credenciales | en un Secret, entregadas como `POSTGRES_HOST`, `POSTGRES_PUERTO`, `POSTGRES_BASE`, `POSTGRES_USUARIO` y `POSTGRES_CONTRASENA` |
| Kafka y Schema Registry | `TICKETERA_EVENTOS_SERVIDORES`, `TICKETERA_EVENTOS_REGISTRO_URL`; los tópicos y esquemas ya existen |
| Keycloak | `TICKETERA_SEGURIDAD_EMISOR`, `TICKETERA_SEGURIDAD_JWKS_URI`, `TICKETERA_SEGURIDAD_AUDIENCIA` con la misma audiencia del monolito, `ticketera-monolito`; el realm no cambia |
| Puertos | público 9090 (`SPRING_GRPC_SERVER_PORT`) e interno 9091 (`TICKETERA_INVENTARIO_INTERNO_PUERTO`), sección 4 |
| Métricas | HTTP en el 8081 (`MANAGEMENT_SERVER_PORT`), solo la ruta `/actuator/prometheus`; ver Métricas, más abajo |
| Dirección de escucha | `SPRING_GRPC_SERVER_ADDRESS=0.0.0.0`. Por defecto es `127.0.0.1`, y vale para los dos puertos de gRPC y para el de las métricas |
| Salud | servicio de salud gRPC en el puerto público, con los nombres `liveness` (sin dependencias) y `readiness` (con la base) |
| Réplicas | dos o más, con HPA |

**Sobre la salud.** Durante los primeros 5 s, más o menos, `liveness` y `readiness` responden `NOT_FOUND`, hasta la primera publicación, así que las probes tienen que esperar ese rato. Además `readiness` solo comprueba la conexión: no revisa las tablas y responde bien aunque falten.

**Plazos y variables de la base.** Los valores por defecto son estos:

| Variable | Por defecto | Qué es |
|---|---|---|
| `POSTGRES_HOST`, `POSTGRES_PUERTO` | `127.0.0.1`, `15432` | sirven en local; en el clúster hay que fijarlas |
| `POSTGRES_BASE`, `POSTGRES_USUARIO`, `POSTGRES_CONTRASENA` | sin valor | obligatorias |
| `TICKETERA_INVENTARIO_BD_TIEMPO_CONEXION_MS` | `1000` | espera por una conexión del pool |
| `TICKETERA_INVENTARIO_BD_CONEXIONES` | `10` | tamaño del pool |
| `TICKETERA_INVENTARIO_BD_TIEMPO_SESION_S` | `2` | límite del inicio de sesión; `0` lo quita |
| `TICKETERA_INVENTARIO_INTERNO_ESPERA_APAGADO` | `10s` | espera del puerto interno al apagarse |
| `TICKETERA_INVENTARIO_EXPIRACION_INTERVALO` | `PT15S` | cada cuánto se expiran reservas |
| `TICKETERA_INVENTARIO_LIMITE_PUBLICO_CONCURRENTES` | `64` | llamadas simultáneas por réplica en el puerto público; el exceso se rechaza sin esperar |
| `TICKETERA_INVENTARIO_LIMITE_INTERNO_CONCURRENTES` | `64` | lo mismo en el puerto interno; debe ser mayor o igual a las réplicas máximas del monolito por 10 (sección 13) |
| `TICKETERA_SEGURIDAD_JWKS_TIEMPO_LIMITE` | `500ms` | plazo para leer las llaves de Keycloak |

**Migraciones.** Las tablas se crean antes de que arranque el servicio, con una ejecución aparte: un Job de Kubernetes, como hook de Helm `pre-install` y `pre-upgrade`, que solo corre Flyway y termina. El servicio no migra al arrancar.

- Ni la migración `V1` ni Flyway crean el esquema: `MigracionesPorModulo` usa `createSchemas(false)`. Hoy lo crea `infra/postgres/init/01-esquemas.sql` y, en las pruebas, una sentencia previa. El Job migra solo el módulo `inventario` (`db/migration/inventario`, con su historial en `inventario.flyway_schema_history`), así que la plataforma crea el esquema junto con la base y el usuario.
- El Job corre antes de que se creen los demás recursos del chart, así que la base y el Secret tienen que existir desde antes. [CONFIRMAR] cómo los entrega la plataforma.
- En `pre-upgrade` las réplicas anteriores siguen atendiendo, así que cada migración debe servir también para la versión que está corriendo.
- El Job usa la misma imagen del servicio con el argumento `migrar`, porque las migraciones ya van dentro del jar: corre Flyway y termina con 0 si salió bien y con 1 si falló. Como espera solo 1 s por la conexión, necesita reintentos o una espera mayor.
- **Cuidado con la `V1`.** La del servicio y la del monolito difieren en los comentarios, así que Flyway les calcula checksums distintos. El modo de migración del servicio no debe apuntar a la base del monolito, ni al revés: falla con `checksum mismatch for migration version 1`. No afecta al arranque normal, que no ejecuta Flyway, ni al corte, que usa una base propia y no copia el historial.
- `helm rollback` restaura los valores de la revisión elegida. Volver a la revisión instalada sin réplicas dejaría el servicio apagado, así que los despliegues y los rollback se hacen sobre revisiones posteriores al escalado.

**Balanceo.** gRPC mantiene conexiones largas, y con un `Service` común las llamadas pueden quedar siempre en el mismo pod. Propuesta, por medir en el clúster:

- Camino interno: un `Service` *headless* y la política `round_robin` en el cliente gRPC del monolito, que ya es su valor por defecto. Para que el cliente descubra las réplicas nuevas, el servidor puede limitar la edad de sus conexiones; eso todavía no está configurado en ningún puerto.
- Camino público: la fachada reparte **por petición**, no por conexión.

### Imagen

Se construye con [Dockerfile](../../servicios/inventario/Dockerfile) desde la carpeta `fase2`, porque la compilación necesita el pom padre, `comun-eventos`, `proto` y `avro`:

```bash
docker build -f servicios/inventario/Dockerfile -t ghcr.io/isaacloarca/ticketera-inventario:<sha12> .
```

| Tema | Valor |
|---|---|
| Base | `gcr.io/distroless/java21-debian12:nonroot` fijada por digest, sin shell, `psql` ni `pg_dump` |
| Usuario | 65532; funciona con la raíz en solo lectura y `/tmp` escribible |
| `ENTRYPOINT` | `java -jar /app/app.jar`, sin `CMD`: sin argumentos arranca el servicio, con `migrar` o `sembrar` corre ese modo y termina |
| Puertos | `EXPOSE 9090 9091 8081`: público, interno y métricas |
| Opciones de la JVM | variable `JAVA_TOOL_OPTIONS`; por defecto `-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError` |
| Contexto de construcción | solo lo que lista [Dockerfile.dockerignore](../../servicios/inventario/Dockerfile.dockerignore); un módulo nuevo en el pom padre hay que agregarlo ahí |

La construcción usa `RUN --mount`, así que necesita BuildKit.

### Métricas

El servicio y el monolito publican sus métricas en formato Prometheus por HTTP. Los dos usan la misma configuración y los mismos nombres, así que una consulta sirve para los dos.

| Tema | Valor |
|---|---|
| Puerto | 8081 (`management.server.port`) |
| Ruta | `/actuator/prometheus` |
| Qué responde ese puerto | solo esa ruta; cualquier otra devuelve 404 |
| Dirección de escucha | la de `SPRING_GRPC_SERVER_ADDRESS`: `127.0.0.1` por defecto y `0.0.0.0` en la imagen del clúster, porque así lo ponen los valores de los charts de Inventario y del monolito |

**Mover el puerto.** Se cambia con `MANAGEMENT_SERVER_PORT`. Sirve cuando el monolito y Inventario corren en la misma máquina, donde los dos querrían el 8081. Pero entonces también chocan en el puerto público de gRPC, que en los dos es el 9090 por defecto: a uno de los dos hay que cambiarle también `SPRING_GRPC_SERVER_PORT`. Por ejemplo, Inventario con `MANAGEMENT_SERVER_PORT=8082` y `SPRING_GRPC_SERVER_PORT=9092`.

**Series propias.**

| Serie | Tipo | Etiquetas |
|---|---|---|
| `grpc_server_handled_total` | contador de llamadas terminadas | `grpc_service`, `grpc_method`, `grpc_code` |
| `grpc_server_handling_seconds` | histograma de duración: `_bucket`, `_count` y `_sum` | `grpc_service`, `grpc_method`, y `le` en `_bucket` |
| `ticketera_asientos_vendidos_total` | contador de asientos vendidos | ninguna |
| `ticketera_asientos_disponibles` | gauge: asientos disponibles de un evento (solo Inventario) | `evento_id` |
| `ticketera_asientos_reservados` | gauge: asientos de un evento con una reserva vigente (solo Inventario) | `evento_id` |
| `ticketera_resiliencia_entrada_rechazos_total` | contador de llamadas rechazadas por el límite | `name` |
| `ticketera_resiliencia_entrada_activas` | llamadas en curso dentro del límite | `name` |
| `ticketera_resiliencia_entrada_limite` | máximo de llamadas simultáneas configurado | `name` |

- Los buckets de `grpc_server_handling_seconds` son, en segundos, `0.005`, `0.01`, `0.025`, `0.05`, `0.1`, `0.25`, `0.5`, `1.0`, `2.5`, `5.0` y `10.0`, más `+Inf`. Micrometer publica además `grpc_server_handling_seconds_max`.
- `grpc_code` usa los nombres de Go: `OK`, `Canceled`, `Unknown`, `InvalidArgument`, `DeadlineExceeded`, `NotFound`, `AlreadyExists`, `PermissionDenied`, `ResourceExhausted`, `FailedPrecondition`, `Aborted`, `OutOfRange`, `Unimplemented`, `Internal`, `Unavailable`, `DataLoss` y `Unauthenticated`.
- No hay una etiqueta llamada `servicio`. El servicio gRPC va en `grpc_service`, por ejemplo `ticketera.v1.InventarioService` o `ticketera.v1.InventarioInternoService`. Las etiquetas salen del descriptor del método, nunca de la petición, así que no aparecen ids de órdenes, usuarios ni asientos.
- En Inventario se miden los dos puertos de gRPC. El interceptor está por fuera del manejo de excepciones, la correlación y la seguridad, así que también cuenta las llamadas rechazadas (`Unauthenticated`). Cada llamada se cuenta una sola vez, termine con respuesta, con una excepción o con una cancelación.
- La salud gRPC también se cuenta, bajo `grpc_service="grpc.health.v1.Health"`. Las sondas de salud pasan por ahí, y eso infla la tasa, así que conviene filtrarla en los tableros de tasa, por ejemplo con `grpc_service!="grpc.health.v1.Health"`.
- Las tres series del límite llevan `name`, que en Inventario vale `inventario-publico` o `inventario-interno` (una por puerto) y en el monolito `monolito-publico`. Un rechazo del límite suma en `ticketera_resiliencia_entrada_rechazos_total` y también en `grpc_server_handled_total` con `grpc_code="ResourceExhausted"`, porque el interceptor de métricas está por fuera. La serie propia dice qué puerto fue y que la causa fue el límite, no un pool agotado, que también sale como `ResourceExhausted`. La ocupación de un puerto es `activas / limite`.
- Además salen las series estándar de Micrometer, como las de la JVM y, en Inventario, las del pool de conexiones.

**Asientos disponibles y reservados.** Son dos gauges por evento, con la etiqueta `evento_id`, y solo los publica Inventario.

- **Disponible** es un asiento con `estado = 'DISPONIBLE'`, la misma cuenta que usa `disponiblesPorZona`. **Reservado** es un asiento en `RESERVADO` cuya reserva está `ACTIVA` y todavía no venció (`expires_at` mayor al instante de la lectura, igual que al confirmar). Los vendidos no entran en ninguna de las dos series.
- Una reserva vencida que aún no se liberó no cuenta como reservada ni como disponible, porque su asiento sigue en `RESERVADO`. Cuando la tarea de expiración la libera, el asiento vuelve a contarse como disponible; eso pasa a más tardar un intervalo de la tarea después del vencimiento (15 s por defecto). Por eso, por unos segundos, disponibles más reservados más vendidos puede dar menos que el total del evento.
- **Caché.** Los valores salen de una sola consulta agrupada, de solo lectura y sin bloquear filas, así que no compite con las ventas. Se guarda el resultado durante la vigencia y cada scrape usa lo guardado, sin ir a la base. La vigencia se configura con la propiedad `ticketera.inventario.metricas.asientos.vigencia` o la variable `TICKETERA_INVENTARIO_METRICAS_ASIENTOS_VIGENCIA`; por defecto es `PT5S` y debe estar entre `PT1S` y `PT5M`. Un valor fuera de ese rango hace que el servicio no arranque. Un valor publicado puede tener hasta una vigencia de atraso.
- **Si la base falla**, el scrape no falla: se conservan los últimos valores y se escribe una sola línea DEBUG, sin traza. No se vuelve a intentar hasta que pase otra vigencia.
- **Qué eventos aparecen.** Un evento se registra la primera vez que una lectura lo muestra con al menos un asiento disponible o reservado. Desde ahí queda publicado mientras viva el proceso: si se agota o ya no tiene nada por vender ni por expirar, sus dos series valen 0, no desaparecen. Así la cantidad de series se limita a los eventos vistos desde el arranque, y el panel muestra 0 y no "sin datos". Si el proceso se reinicia, un evento agotado deja de aparecer. No hay un tope numérico.
- **Varias réplicas.** Todas leen la misma base y reportan el mismo valor. Un panel debe agregarlas con `max` o `avg`, nunca con `sum`, porque sumaría el mismo asiento una vez por réplica.
- **Lo que no se midió.** No se probó cuánto cuesta la consulta con tablas muy grandes: recorre `asientos_evento` filtrando por estado, y el índice actual no ayuda con eso, así que cada réplica la repite cada 5 s. Tampoco se midió el efecto de que esa lectura use uno de los 2 hilos programados, que comparte con la expiración: si la base está lenta, puede retrasar la expiración hasta el tiempo de espera de la conexión (1 s por defecto).

**`DeadlineExceeded` y `Canceled`.** Cuando una llamada se cancela, el servidor no recibe del cliente el motivo. Lo que hace es mirar el plazo de la llamada: si le faltan 50 ms o menos, la cuenta como `DeadlineExceeded` y si no, como `Canceled`. El margen existe porque el reloj del cliente empezó a contar antes que el del servidor, así que cuando el plazo del cliente vence al servidor todavía le pueden faltar unos milisegundos. Por eso no es una señal exacta: un cliente que cancela a mano dentro de esos 50 ms antes del plazo se cuenta como `DeadlineExceeded`. Además, una llamada cancelada se anota cuando el servicio termina de verdad, y su duración incluye todo ese tiempo.

**`ticketera_asientos_vendidos_total`.**

- Suma 1 por cada asiento que pasa a `VENDIDO`, solo si esa llamada cambió la fila, y solo después del commit. Repetir la confirmación, un rollback o un commit que falla no suman.
- Vive en la memoria del proceso: al reiniciar el servicio vuelve a cero, aunque la base tenga ventas.
- Es por réplica. Para el total hay que sumar las réplicas, por ejemplo con `sum(increase(ticketera_asientos_vendidos_total[1h]))`.
- La fuente de verdad sigue siendo la base de datos y su [auditoría](../../servicios/inventario/auditoria/README.md). Si el proceso muere justo después del commit, esa venta queda en la base y no en el contador, y las ventas que llegan con la copia del corte tampoco se cuentan.
- En el monolito la serie solo existe con el destino `en-proceso`. Con `grpc` el monolito no tiene el repositorio de asientos ni vende asientos, y no publica la serie. Así, al sumar los dos servicios, cada venta se cuenta una sola vez.

**Kafka.** El lag de Kafka no lo calculan los servicios.

Lo que se comprobó con la imagen y lo que falta, que es el raspado de Prometheus en el clúster, está en la sección 14 y en la sección 15.

## 11. Migración y corte

### Sin sincronización continua

No se replican cambios entre las dos bases ni hay doble escritura. En todo momento los datos de Inventario tienen un solo dueño que escribe: el monolito antes del corte y el servicio nuevo, con sus réplicas, después. Antes de la copia definitiva, el disparador congela los asientos y las reservas de la base vieja, y su outbox deja de cambiar cuando el monolito reinicia sin ese esquema. Los ensayos de la copia solo leen la base vieja.

### La propiedad `ticketera.inventario.destino`

| Valor | Qué hace el monolito |
|---|---|
| `en-proceso` (por defecto) | todo como hoy, también la migración del esquema `inventario` |
| `grpc` | Órdenes llama a `InventarioInternoService`; el monolito apaga su `InventarioService`, la expiración, la siembra y la publicación del esquema `inventario`. Tampoco migra ese esquema: no necesita que exista ni tener permisos sobre él, y no lo crea |

Se fija con `TICKETERA_INVENTARIO_DESTINO`, y un valor distinto de esos dos detiene el arranque con un mensaje. Con `grpc` el cliente del monolito usa estas variables:

| Variable | Por defecto |
|---|---|
| `TICKETERA_INVENTARIO_GRPC_DIRECCION` | `dns:///127.0.0.1:9091` |
| `TICKETERA_INVENTARIO_GRPC_BALANCEO` | `round_robin` |
| `TICKETERA_INVENTARIO_GRPC_PLAZO_CONFIRMAR` | `2s` |
| `TICKETERA_INVENTARIO_GRPC_PLAZO_LIBERAR` | `2s` |
| `TICKETERA_INVENTARIO_GRPC_PLAZO_OBTENER_VIGENTE` | `1s` |

Sobre el cliente:

- Pone el plazo en cada llamada, sin pasarse del plazo de la llamada que la origina.
- Envía `x-correlation-id`.
- Va sin TLS, porque es tráfico interno, y no reintenta por sí mismo: los reintentos, el circuit breaker y el límite de llamadas simultáneas los pone la protección que lo envuelve (sección 13).
- Si una llamada falla con `UNAVAILABLE`, pide reconectar sin cumplir la espera de gRPC, como máximo una vez por segundo. Usa `resetConnectBackoff`, que grpc-java marca como experimental.
- Solo toma como rechazo las parejas de código y razón de este contrato. Ante `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `RESOURCE_EXHAUSTED` o `CANCELLED` no da nada por hecho: la Saga reintenta el paso más tarde y `CrearOrden` responde `UNAVAILABLE` con razón `INVENTARIO_NO_DISPONIBLE`, para que el comprador pueda intentar de nuevo.

El código en proceso se queda en el monolito hasta que el corte esté validado y se borra al final. Así, mientras tanto, se puede volver atrás.

### Orden del corte

Los scripts de estos pasos están en [corte/](../../servicios/inventario/corte/README.md), con los comandos. Se corren desde un pod con el cliente de PostgreSQL 18, porque la imagen del servicio no trae `psql` ni `pg_dump`.

1. **Preparar.** Existen la base, el usuario y el Secret. El Job migra la base nueva. El servicio queda instalado **sin réplicas** y sin HPA, para que no arranque antes de tiempo. El chart tiene que permitir instalarlo así.
2. **Ensayar** la copia y la comprobación de equivalencia, sin detener nada. Se puede repetir las veces que haga falta.
3. **Pausar las escrituras.** La fachada rechaza `ReservarAsiento` con `UNAVAILABLE`. En la base vieja se agrega un disparador (`pausar_escrituras.sql`) que impide insertar, modificar, borrar o vaciar con `TRUNCATE` en `asientos_evento` y `reservas`, para que nada escriba por otro camino. La outbox queda fuera porque el publicador todavía tiene que marcarla. [CONFIRMAR con el tutor] que una pausa corta es aceptable.
4. **Vaciar la outbox.** Se espera a que no queden filas publicables en `inventario.outbox`; las abandonadas por error permanente no cuentan (`filas_publicables.sql`, consulta abajo).
5. **Reiniciar el monolito** con `destino=grpc`.
6. **Copiar** (`copiar_inventario.sh`). En una sola transacción de la base nueva se cargan las tres tablas en este orden: `asientos_evento`, `reservas`, `outbox`. La outbox va completa, también las filas abandonadas. Si el destino ya tiene filas, el script se niega, salvo que se pase `--vaciar` y `CORTE_CONFIRMAR_VACIAR` repita el nombre de la base destino.
7. **Comprobar la equivalencia** (`equivalencia.sql`). Si no coincide, se quita el disparador y se vuelve a `en-proceso`; todavía no se perdió nada.
8. **Arrancar Inventario**, enviar a él los métodos públicos desde la fachada, quitar la pausa y hacer una compra de prueba.

Variables de los scripts:

| Variable | Por defecto |
|---|---|
| `CORTE_ORIGEN_HOST`, `CORTE_ORIGEN_BASE`, `CORTE_ORIGEN_USUARIO`, `CORTE_ORIGEN_CONTRASENA` | sin valor |
| `CORTE_DESTINO_HOST`, `CORTE_DESTINO_BASE`, `CORTE_DESTINO_USUARIO`, `CORTE_DESTINO_CONTRASENA` | sin valor |
| `CORTE_ORIGEN_PUERTO`, `CORTE_DESTINO_PUERTO` | `5432` |
| `CORTE_CONFIRMAR_VACIAR` | sin valor; solo para `--vaciar` |
| `TICKETERA_EVENTOS_MAXIMO_INTENTOS` | `20` |
| `CORTE_ESPERA_MAXIMA_S` | `300` |

Filas publicables de la outbox. La condición es la misma de `PendientesJdbc`: el prefijo es `Error permanente: ` y el máximo por defecto son 20 intentos (si se cambió con `TICKETERA_EVENTOS_MAXIMO_INTENTOS`, la consulta usa ese número).

```sql
SELECT count(*) FROM inventario.outbox
WHERE publicado_en IS NULL
  AND (intentos < 20 OR ultimo_error IS NULL OR ultimo_error NOT LIKE 'Error permanente: %');
```

`filas_publicables.sql` repite esta condición cada segundo hasta que no queda ninguna fila, con un límite de `CORTE_ESPERA_MAXIMA_S`.

Si Kafka está caído y no se puede esperar, el corte sigue y esas filas las publica el servicio nuevo. Las abandonadas se copian con su `id` para no perder el rastro, y el publicador nuevo las sigue ignorando si usa el mismo `ticketera.eventos.maximo-intentos`. Si algo se publicara dos veces en la ventana del corte, los consumidores lo descartan por `eventId`.

La copia conserva **los mismos identificadores**: `reserva_id`, `asiento_id` y el `id` de cada fila de la outbox, que es su `eventId`. Las reservas `ACTIVA` mantienen su `expires_at`, sin reiniciar los 10 minutos, y las ventas pasan con su `orden_id`. El disparador no se copia, porque se cargan solo datos.

La copia se puede repetir con `--vaciar`, pero **solo es válida antes del paso 8**. Con el servicio en marcha, borraría reservas nuevas.

Las reservas que venzan durante la pausa las expira el servicio al arrancar. Por eso la pausa tiene que ser corta: un pago aprobado sobre una de ellas termina revertido. Cuánto dura en la práctica todavía no se midió [CONFIRMAR].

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

**Antes de arrancar Inventario:** se quita el disparador (`reanudar_escrituras.sql`), se vuelve a `en-proceso` y se quita la pausa.

**Después de que Inventario recibió escrituras**, cambiar solo la propiedad no alcanza: el monolito no conocería las reservas ni las ventas nuevas y podría **vender dos veces el mismo asiento**. Hay que devolver los datos:

1. Pausar `ReservarAsiento` en la fachada.
2. Esperar a que la outbox de Inventario no tenga filas publicables y dejar el servicio sin réplicas.
3. Si al monolito se le habían quitado los permisos sobre el esquema (`inventario revocar` de [corte.sh](../../infra/datos/postgres/corte/corte.sh)), devolverlos con `inventario restaurar`: con `en-proceso` y sin esos permisos el monolito no arranca.
4. En la base vieja, quitar el disparador y cargarla desde la nueva con `copiar_inventario.sh --vaciar`, poniendo la nueva como origen y la vieja como destino. El historial de Flyway no se copia.
5. Comprobar la equivalencia.
6. Reiniciar el monolito con `en-proceso`, devolver la ruta en la fachada y quitar la pausa.

Las filas ya publicadas conservan `publicado_en`, así que no se vuelven a enviar. Este camino solo existe mientras el monolito tenga el código en proceso y mientras las dos bases tengan el mismo esquema.

**Qué hace el monolito al volver a `en-proceso`.** Migra el esquema `inventario` como siempre. Si solo se le habían quitado los permisos, después de restaurarlos funciona sin tener que sembrar otra vez, porque las tablas siguen ahí. En una base que nunca las tuvo, porque el monolito siempre arrancó con `grpc`, las crea y siembra los asientos (el esquema sí tiene que existir antes). Esos asientos salen todos disponibles, así que esto no reemplaza la devolución de datos.

## 13. Plazos, reintentos y carga

**Del lado del monolito, los plazos, los reintentos, el circuit breaker y el límite de llamadas simultáneas ya están hechos** y usan los valores por defecto de `application.yml` (`ticketera.resiliencia.inventario.*`, o la variable `TICKETERA_RESILIENCIA_INVENTARIO_<NOMBRE>`). Todavía no se midieron con carga. El backpressure del servicio también está hecho, con los valores por defecto de más abajo, que tampoco se midieron con carga. Los plazos son los de la sección 11.

Las tres operaciones son idempotentes, así que todas se reintentan. Cada intento tiene su plazo, y entre un intento y el siguiente hay una espera exponencial de 200 ms, con factor 2 y variación de 50 %, es decir, entre 100 y 300 ms.

| Operación | Intentos máximos | Plazo por intento | Espera entre intentos | Peor caso total |
|---|---|---|---|---|
| `ObtenerReservaVigente` | 2 | 1 s | 100 a 300 ms | 2.3 s |
| `ConfirmarReserva` | 2 | 2 s | 100 a 300 ms | 4.3 s |
| `LiberarReserva` | 2 | 2 s | 100 a 300 ms | 4.3 s |

El peor caso son los dos intentos con su plazo completo más la espera más larga entre ellos (300 ms).

**Qué se reintenta.** Solo cuando Inventario no da un resultado: `UNAVAILABLE`, `DEADLINE_EXCEEDED` y `CANCELLED`.

**Qué no se reintenta.**

- `RESOURCE_EXHAUSTED`: Inventario está saturado y insistir no ayuda. Tampoco se reintenta un rechazo local, es decir, el circuito abierto o el límite de llamadas lleno.
- Los resultados de negocio, que son la respuesta del servicio y no una falla: `ARGUMENTO_INVALIDO`, `NO_ENCONTRADO`, `RESERVA_NO_VIGENTE` y `TRANSICION_INVALIDA`. No abren el circuito.
- Cualquier otro código o razón que el contrato no define cuenta como falla y no se reintenta.

`ConfirmarReserva` con `NO_VIGENTE` y `LiberarReserva` con `YA_LIBRE` son respuestas normales, no errores: no se reintentan y no cuentan como falla del circuito.

| Parámetro | Valor por defecto |
|---|---|
| Circuit breaker de Inventario | ventana de las últimas 20 llamadas, sin decidir antes de tener 10; se abre con 50 % de fallas o con 50 % de llamadas de más de 1 s; queda abierto 10 s, pasa solo a semiabierto y prueba con 3 llamadas |
| Límite de llamadas simultáneas | 10 por réplica del monolito, sin espera, aparte del de Pagos |

Con el circuito abierto o el límite lleno, el cliente lanza `InventarioSinRespuesta` sin llamar al servicio. Qué hace la Saga con eso está en la sección 14 de [saga.md](saga.md).

**Backpressure del servicio.** Cada puerto limita cuántas llamadas atiende a la vez y rechaza el exceso con `RESOURCE_EXHAUSTED` y razón `INVENTARIO_SATURADO`, sin esperar y antes de tocar la base (sección 2). Son dos contadores independientes: si el público se llena, el interno sigue atendiendo, y al revés.

| Puerto | Variable | Por defecto | Qué cuenta |
|---|---|---|---|
| Público (9090) | `TICKETERA_INVENTARIO_LIMITE_PUBLICO_CONCURRENTES` | 64 por réplica | todos los métodos salvo la salud |
| Interno (9091) | `TICKETERA_INVENTARIO_LIMITE_INTERNO_CONCURRENTES` | 64 por réplica | los tres métodos de `InventarioInternoService` |

Un valor menor que 1 impide el arranque. El cliente de la entrada pública puede reintentar con espera y el mismo `request_id`; el cliente del monolito no reintenta `RESOURCE_EXHAUSTED` y lo trata como "sin respuesta" (arriba). Quien pierde un asiento sigue recibiendo `FAILED_PRECONDITION`, que no se reintenta. El puerto interno tiene su propio límite para que una venta flash no deje sin atención a las compras que ya están en curso.

**El monolito también limita su entrada.** El puerto público del monolito (9090) rechaza el exceso con `RESOURCE_EXHAUSTED` y razón `MONOLITO_SATURADO`, con el límite `TICKETERA_ENTRADA_CONCURRENTES` (64 por réplica por defecto). La salud no cuenta. Es un solo contador para todo el 9090.

**El límite interno tiene que alcanzar para el monolito.** Cada réplica del monolito puede tener hasta 10 llamadas a Inventario a la vez (el límite de la tabla de arriba). Con 6 réplicas como máximo llegan hasta 60 al mismo tiempo, así que el límite interno debe ser mayor o igual a las réplicas máximas por 10; con 64 alcanza con ese supuesto. Si se suben las réplicas o el límite de cada una, hay que subir también este valor, porque si no el propio monolito empezaría a recibir rechazos.

**Comportamientos conocidos.**

- El límite corre antes que la seguridad, en el monolito y en Inventario. Con el puerto lleno, un cliente sin token recibe `RESOURCE_EXHAUSTED` y no `UNAUTHENTICATED`.
- Una llamada de Órdenes ocupa un lugar en el puerto del monolito mientras espera a Inventario y otro en el puerto de Inventario.

**Riesgos sin medir.**

- Los límites quedan apilados: el del monolito (64), el de llamadas a Inventario por réplica (10) y los de Inventario (64 y 64). Cuál se llena primero depende de la carga real y no se midió.
- Los dos puertos de Inventario comparten un pool de 10 conexiones (`TICKETERA_INVENTARIO_BD_CONEXIONES`) con 1 s de espera por conexión. Los límites admiten hasta 64 + 64 llamadas dentro, mucho más que el pool, así que bajo carga varias esperarán una conexión y las que no la consigan recibirán `INVENTARIO_SATURADO` por el pool. No se sabe si un puerto puede dejar sin conexión al otro.
- En el monolito, la espera por una conexión del pool es de 30 s y no se ajustó.
- Los valores 64, 64 y 64 son una propuesta.
- No se sabe cómo cuenta Envoy un `RESOURCE_EXHAUSTED` del servicio para expulsar un pod (`consecutive_5xx`). Hay que mirarlo en el clúster.
- No se verificó si la reflexión de gRPC está activa en el puerto público; si lo está, cuenta contra el límite como cualquier otro método.

## 14. Pruebas

Las pruebas corren con `./mvnw -B test` desde `fase2/`. De las que se nombran abajo, las que necesitan base usan Testcontainers y se omiten si no hay Docker. Las de los límites y del pool agotado se corrieron con Docker disponible.

Lo que ya se prueba:

- Los [fixtures](fixtures/README.md) de Inventario, de los dos lados: el servicio los ejecuta por sus dos puertos (`FixturesDeInventarioTest`) y el cliente del monolito reproduce contra un servidor de prueba los cuatro ejemplos de las operaciones internas (`ReservasEnInventarioRemotoTest`).
- 200 solicitudes por un asiento contra **una sola instancia** (`ConcurrenciaReservaTest`).
- Dos expiraciones a la vez sobre la misma base dejan un solo `ReservaExpirada` por reserva, y una reserva que falla no detiene a las demás (`ExpiracionJdbcTest`).
- Dos publicadores a la vez no repiten mensajes (`DosPublicadoresTest`).
- La copia y la equivalencia con los cuatro estados de reserva y filas pendientes en la outbox (`CorteDeInventarioTest`). Las dos bases usan la `V1` del servicio.
- 2,000 solicitudes a la vez por los 1,000 asientos de la final, 2 por asiento (`VentaFlashTest`): quedan 1,000 reservas, ninguna repetida, y la auditoría no devuelve filas. La ráfaga tardó entre 0.6 y 0.7 s en una máquina de desarrollo, **con una sola instancia, sin gRPC y con 40 conexiones**: no es la capacidad del servicio.
- La auditoría de Inventario encuentra cada problema metido a propósito (`AuditoriaSobreventaTest`).
- Lo que siembra el servicio es igual, fila por fila, a lo que dejan las migraciones de Catálogo (`IdsDeCatalogoTest`).
- La auditoría de Órdenes encuentra cada problema y falla si le falta un parámetro (`AuditoriaDeOrdenesTest`, en el monolito).
- Las métricas, con llamadas reales a los dos puertos de gRPC y lectura de `/actuator/prometheus` (`PuertoDeMetricasTest`, `MetricasDeLlamadasTest` e `InterceptorDeMetricasTest`, en el servicio y en el monolito). El contador de asientos vendidos se prueba con PostgreSQL real, con rollback, commit fallido y confirmaciones a la vez (`AsientosVendidosTest`, en los dos), y con `grpc` el monolito no publica la serie.
- La consulta de asientos disponibles y reservados, con PostgreSQL real y conteos exactos: eventos sin nada que contar, reservas vigentes, vencidas, confirmadas y liberadas, y la comparación de la vigencia con el instante recibido (`ConteoDeAsientosJdbcTest`).
- La caché de esas series, con un conteo falso y un reloj manual: una lectura por vigencia aunque la pidan varios hilos, el evento que desaparece queda en 0, la falla de la base conserva los valores y deja una sola línea DEBUG, y la vigencia fuera de rango no deja crear la clase (`MetricasDeAsientosTest`).
- Las dos series con el servicio completo, leyendo `/actuator/prometheus` al reservar, confirmar, liberar y expirar, con un evento agotado que sigue en 0 y un arranque que falla con una vigencia inválida (`AsientosPorEventoTest`, con PostgreSQL real).
- La imagen de Inventario, con Docker y a mano: se construyó y declara los puertos 8081, 9090 y 9091. Con `SPRING_GRPC_SERVER_ADDRESS=0.0.0.0` y los puertos 9090 y 8081 publicados en `127.0.0.1`, el 8081 responde 200 en `/actuator/prometheus` y 404 en `/actuator` y en `/error`, y el 9090 responde. Una llamada de salud con `grpcurl` devolvió `SERVING` y quedó contada como `grpc_server_handled_total` con `grpc_code="OK"`, `grpc_method="Check"` y `grpc_service="grpc.health.v1.Health"`; también salió `grpc_server_handling_seconds_max`. Sin esa variable, el 8081 no se alcanza desde fuera del contenedor.
- Los límites de entrada. El interceptor (`InterceptorDeLimiteTest`) rechaza sin esperar, devuelve el lugar al terminar, fallar o cancelarse la llamada y no cuenta la salud. Con el servicio completo, el puerto público lo aplica y se rechaza sin tocar la base (`LimiteEnElPuertoPublicoTest`); los dos puertos cuentan por separado, la salud responde con el límite lleno y las series salen por el 8081 con su `name` (`LimitesDeLosPuertosTest`); la cadena del puerto interno tiene el orden descrito en la sección 4 (`CadenaInternaTest`). En el monolito, `LimiteEnLaAplicacionCompletaTest` y `ConfiguracionDeLimiteTest` hacen lo mismo con el 9090.
- El pool agotado responde `INVENTARIO_SATURADO` por los dos puertos con un pool real, y una base caída con el pool agotado sigue siendo `BASE_NO_DISPONIBLE` (`PoolAgotadoEnLosPuertosTest`, `FallasDeBaseEnLosPuertosTest` y `PoolAgotadoTest`). Un pool agotado se registra en nivel DEBUG, sin traza (`RegistroDelPoolAgotadoTest`).

**La sobreventa se frena en dos capas.** La reserva es un `UPDATE` condicionado a `estado = 'DISPONIBLE'`, y además el índice único parcial `una_reserva_viva_por_asiento` no admite dos reservas vivas del mismo asiento. Se probó a mano: quitando solo la condición, `VentaFlashTest` siguió pasando, porque el índice rechaza la segunda reserva y la transacción se deshace; quitando también el índice, falló con 2,000 reservas en lugar de 1,000.

Lo que todavía no:

- La concurrencia contra dos réplicas.
- El recorrido completo de una compra con el monolito en `grpc` contra el servicio levantado [CONFIRMAR].
- `sembrar` desde el jar empaquetado y como Job en el clúster [CONFIRMAR].
- Correr las auditorías en medio de una venta [CONFIRMAR].
- El rollback después de haber reservado y vendido en el servicio nuevo.
- La copia desde la base que migró el monolito, ni entre dos servidores.
- La publicación real desde Inventario a Kafka y Schema Registry.
- Las NetworkPolicy, el balanceo y las probes, que necesitan el clúster.
- Que Prometheus raspe `/actuator/prometheus` dentro del clúster [CONFIRMAR].
- Una base que deja de contestar a mitad de una consulta: no hay `socketTimeout`, así que la petición podría quedar esperando [CONFIRMAR].
- Los límites de entrada con carga real y con varias réplicas, y cómo se reparte el pool de conexiones entre los dos puertos.

## 15. Por confirmar

- Cómo entrega la plataforma la base y el Secret antes del Job de migración (sección 10).
- La pausa de escrituras durante el corte, con el tutor, y cuánto dura (sección 11).
- La tecnología de la fachada y cómo pausa un método.
- Que `sembrar` funcione desde el jar empaquetado y como Job en el clúster, y cuándo se activa ese Job (sección 9).
- El recorrido completo de una compra con el monolito en `grpc` (sección 14).
- El regreso a `en-proceso` en una base que nunca tuvo las tablas de Inventario no se probó de punta a punta: el paso de carga necesita que las tablas existan y solo las crea un arranque con `en-proceso` (sección 12) [CONFIRMAR].
- Que Prometheus raspe `/actuator/prometheus` de Inventario y del monolito dentro del clúster [CONFIRMAR].

Por medir o verificar en el clúster: que se apliquen las NetworkPolicy, el balanceo de gRPC (`Service` *headless* con `round_robin` en el camino interno y reparto por petición en la fachada), los valores de la sección 13, incluidos los límites de entrada de Inventario y del monolito.

## 16. Seguimiento

- Evaluar usar la hora de PostgreSQL como única fuente del vencimiento, si el desfase entre réplicas llega a notarse. Las pruebas que hoy adelantan un reloj falso tendrían que ajustarse.
