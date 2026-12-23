# Plataforma Ticketera: fase 2

En la Fase 2, Inventario (Java) y Pagos (Go) salieron del monolito como servicios con base propia, detrás de una fachada Envoy que enruta por método (Strangler Fig). Todo corre en un clúster kubeadm de tres nodos en GCP, con Helm, Jenkins, Prometheus y Grafana.

| Para | Ver |
|---|---|
| Entender qué se hizo y con qué evidencia | [Documento técnico](docs/README.md) |
| Crear el clúster e instalar la plataforma | [infra/README.md](infra/README.md) y [infra/kubeadm/README.md](infra/kubeadm/README.md) |
| Instalar los servicios y hacer los cortes de datos | [Corte de Inventario](infra/datos/postgres/corte/README.md) y [corte de Pagos](servicios/pagos/corte/README.md) |
| Diagnosticar fallas en el clúster | [Runbook](docs/runbook/README.md) |
| Nombres, puertos, Secrets y métricas compartidos | [Acuerdos de infraestructura](docs/acuerdos-infra.md) |

El resto de este README describe el entorno de desarrollo heredado de la Fase 1: un solo ejecutable (el monolito) que reúne varios módulos con arquitectura hexagonal. La infraestructura que necesita (PostgreSQL, Kafka, Schema Registry, Redis y Keycloak) se levanta con Docker Compose, y el monolito también corre ahí. Para desarrollar se puede ejecutar fuera, desde tu máquina.

## Qué hay en esta carpeta

| Ruta | Para qué sirve |
|---|---|
| `servicios/inventario/`, `servicios/pagos/` | Servicios extraídos en la Fase 2: código, Dockerfile y scripts de su corte de datos |
| `charts/` | Charts de Helm del monolito, los servicios y la fachada, con la librería común `ticketera-lib` |
| `infra/` (Fase 2) | Clúster kubeadm, datos, Kafka, Keycloak, observabilidad y Jenkins (ver [infra/README.md](infra/README.md)) |
| `Jenkinsfile` | Pipeline de entrega: pruebas, imagen por commit y despliegue con Helm |
| `docker-compose.yml` | Infraestructura y monolito, con el nombre de proyecto `ticketera_fase1` |
| `.env.example` | Plantilla de variables de entorno |
| `infra/postgres/init/` | Scripts que crean los esquemas y la base de Keycloak |
| `infra/kafka/topicos.txt` | Lista de tópicos que se crean al iniciar Kafka |
| `infra/schema-registry/` | Script que registra los esquemas de los eventos |
| `avro/` | Un esquema Avro por cada evento de dominio (ver [catálogo](docs/catalogo-eventos.md)) |
| `keycloak/import/` | Carpeta de los realms que Keycloak importa al arrancar |
| `scripts/` | Scripts para pedir tokens de prueba, simular fallas de autenticación y permisos y la prueba de humo |
| `monolito/` | Ejecutable único: arranque, configuración, seguridad, publicador de eventos, Dockerfile y pruebas de arquitectura |
| `nucleo-plataforma/` | Módulo de Catálogo |
| `nucleo-operacion/` | Módulo de Notificaciones: boletos con código QR |
| `nucleo-aplicacion/` | Módulos de Inventario, Órdenes y Pagos (ver su `README.md`) |
| `pruebas/` | Prueba de 200 solicitudes simultáneas, flujo de compra con grpcurl y, en la Fase 2, la venta flash (`venta-flash/`), el drain de un worker (`drain/`) y las pruebas de la plataforma (`plataforma/`) |
| `docs/` | [Documento técnico](docs/README.md), diagramas, ADR y evidencia |
| `proto/` | Contratos gRPC compartidos (ver `proto/README.md`) |

## Requisitos

- Docker con Docker Compose.
- JDK 21, solo para compilar o ejecutar fuera de Compose. No hace falta instalar Maven: el wrapper (`./mvnw`) descarga el que necesita la primera vez.
- Para los scripts de prueba: Python 3.9 o posterior y [`grpcurl`](https://github.com/fullstorydev/grpcurl).

## Preparar el archivo .env

Desde esta carpeta:

```
cp .env.example .env
```

Abre `.env` y llena los datos de acceso, que vienen vacíos a propósito:

| Variable | Qué es |
|---|---|
| `POSTGRES_USUARIO`, `POSTGRES_CONTRASENA`, `POSTGRES_BASE` | Usuario, contraseña y base principal de PostgreSQL |
| `KEYCLOAK_BASE`, `KEYCLOAK_BASE_USUARIO`, `KEYCLOAK_BASE_CONTRASENA` | Base y usuario propios de Keycloak dentro del mismo PostgreSQL |
| `KEYCLOAK_ADMIN_USUARIO`, `KEYCLOAK_ADMIN_CONTRASENA` | Cuenta administradora inicial de Keycloak |
| `KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA` | Contraseña de los usuarios de prueba del realm `ticketera` |

Los puertos ya traen su valor por defecto; cámbialos solo si alguno está ocupado en tu máquina.

`TICKETERA_PAGOS_MODO` elige cómo responde la pasarela de pagos simulada: `APROBAR` (por defecto), `RECHAZAR`, `RECHAZAR_FONDOS` o `APROBAR_TARDE`. Los detalles están en `nucleo-aplicacion/README.md`.

Usa contraseñas **sin espacios** y sin caracteres como `$`, comillas (`"` o `'`) o `#`. Docker Compose y el shell los interpretan de forma especial y la contraseña llegaría cambiada.

El archivo `.env` está en `.gitignore` y no se sube al repositorio.

### KEYCLOAK_HOSTNAME (opcional)

Keycloak necesita una dirección pública fija para que el emisor (`iss`) de sus tokens no cambie según cómo se le acceda. Si no defines `KEYCLOAK_HOSTNAME`, se calcula sola como `http://localhost:<KEYCLOAK_PUERTO>`, así que sigue al puerto que elijas. Agrega la línea `KEYCLOAK_HOSTNAME=...` a tu `.env` solo si necesitas otra dirección, y escríbela como URL completa con puerto.

## Levantar la plataforma

```
docker compose up -d
docker compose ps
```

Espera a que todos los servicios aparezcan como `healthy`. La primera vez tarda varios minutos: se construye la imagen del monolito y Keycloak crea su base. Los contenedores `kafka-topicos` y `esquemas-avro` hacen su tarea y terminan; solo aparecen con `docker compose ps -a`.

Compose reutiliza la imagen que ya construyó. **Después de cambiar código** hay que pedirle que la rehaga:

```
docker compose up -d --build
```

Todos los puertos se publican únicamente en `127.0.0.1`:

| Servicio | Puerto por defecto | Variable |
|---|---|---|
| PostgreSQL | 15432 | `POSTGRES_PUERTO` |
| Kafka (para el host) | 19092 | `KAFKA_PUERTO` |
| Schema Registry | 18081 | `SCHEMA_REGISTRY_PUERTO` |
| Redis | 16379 | `REDIS_PUERTO` |
| Keycloak | 18180 | `KEYCLOAK_PUERTO` |
| Monolito (gRPC) | 19090 | `MONOLITO_PUERTO` |

Dentro de la red de Compose los servicios se hablan por nombre (por ejemplo `kafka:9092`); los puertos de la tabla son para usarlos desde tu máquina.

### Comprobaciones rápidas

```
docker compose exec postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\dn"'
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
curl http://127.0.0.1:18081/subjects
docker compose exec redis redis-cli ping
curl http://127.0.0.1:18180/realms/master
```

Si cambiaste algún puerto en `.env`, usa el tuyo en las llamadas con `curl`.

Los tópicos salen de `infra/kafka/topicos.txt`: para agregar uno, añade una línea y ejecuta `docker compose run --rm kafka-topicos`.

## El monolito en Compose

El servicio `monolito` se construye con `monolito/Dockerfile`, usando esta carpeta como contexto. La imagen final es `ticketera/monolito:0.1.0`, no trae shell y corre con un usuario sin privilegios. Arranca cuando PostgreSQL, Kafka, Schema Registry, Redis y Keycloak están sanos y terminaron las tareas de tópicos y esquemas.

```
docker compose up -d monolito
docker compose logs -f monolito
./scripts/prueba_humo.sh
```

Las direcciones internas (`postgres:5432`, `kafka:9092`, `http://schema-registry:8081`, `redis:6379`, las llaves en `keycloak:8080`) están fijas en `docker-compose.yml`. Del `.env` solo toma los datos de PostgreSQL, los puertos, `KEYCLOAK_HOSTNAME` y `TICKETERA_PAGOS_MODO`: las demás variables `TICKETERA_...` que pongas ahí no llegan al contenedor.

La comprobación de salud pregunta por `readiness` al servicio gRPC de salud, que incluye PostgreSQL: con la base caída el servicio responde `NOT_SERVING` en menos de un minuto y el contenedor pasa a `unhealthy` en un par de minutos, aunque Docker no lo reinicia por eso. Kafka, Redis y Keycloak no cuentan.

## Compilar

```
./mvnw verify
```

Compila el monolito, genera las clases gRPC a partir de `proto/` y corre las pruebas. El serializador Avro se descarga del repositorio Maven de Confluent. Las pruebas que necesitan PostgreSQL, Kafka o Redis usan Testcontainers; si no hay Docker disponible se omiten en lugar de fallar. Para armar solo el jar sin pruebas: `./mvnw -DskipTests package`.

## Ejecutar el monolito desde tu máquina

Levanta la infraestructura sin el monolito de Compose, para que no haya dos publicando los mismos eventos. Si ya estaba arriba, detenlo con `docker compose stop monolito`.

```
docker compose up -d postgres kafka kafka-topicos schema-registry esquemas-avro redis keycloak
```

Con el jar compilado, carga el `.env` y arranca:

```
set -a
. ./.env
set +a
java -jar monolito/target/monolito-0.1.0-SNAPSHOT.jar
```

El monolito se conecta a PostgreSQL con estas variables:

| Variable | Obligatoria | Valor por defecto |
|---|---|---|
| `POSTGRES_BASE` | Sí | no tiene |
| `POSTGRES_USUARIO` | Sí | no tiene |
| `POSTGRES_CONTRASENA` | Sí | no tiene |
| `POSTGRES_HOST` | No | `127.0.0.1` |
| `POSTGRES_PUERTO` | No | `15432` |

No dejes `POSTGRES_PUERTO` vacío en el `.env` al cargarlo: una variable vacía cuenta como definida y la conexión quedaría con un puerto en blanco.

Si falta alguna de las obligatorias, el arranque se detiene con un registro cuyo mensaje dice cuál es:

```
APPLICATION FAILED TO START
...
Faltan variables de entorno obligatorias para conectar con PostgreSQL: POSTGRES_USUARIO
...
Defina esas variables de entorno, por ejemplo cargando el archivo .env, y vuelva a arrancar.
```

Al arrancar, el servidor gRPC queda escuchando en `127.0.0.1:9090` con el servicio de [Catálogo](#catálogo) y el de salud. Más detalles en `proto/README.md`.

## Eventos y publicador de la Outbox

Cada módulo guarda sus eventos en `<modulo>.outbox`, en la misma transacción que el cambio de negocio. El monolito tiene un solo publicador que cada segundo lee las filas pendientes, las convierte al esquema Avro de `avro/` y las envía a Kafka. Las decisiones están en [`docs/adr/ADR-006`](docs/adr/ADR-006-publicacion-de-eventos-con-relay-unico.md) y la lista de eventos en [`docs/catalogo-eventos.md`](docs/catalogo-eventos.md).

- Hoy solo existe `notificaciones.outbox`. Las tablas de otros módulos se detectan solas (se revisa cada 30 segundos).
- La clave del mensaje es el `reservaId`; los headers son `x-correlation-id` y `eventId`.
- Los esquemas los registra `esquemas-avro` en el sujeto `<tópico>-value`; el publicador no registra nada.
- El monolito arranca aunque Kafka o Schema Registry no respondan.

### Estados de una fila

| Estado | Cómo se ve | Qué pasa |
|---|---|---|
| Pendiente | `publicado_en` vacío | se publica en el siguiente ciclo |
| Publicada | `publicado_en` con fecha | Kafka confirmó el envío |
| Reintentando | `publicado_en` vacío y `ultimo_error` con la causa | falló el envío (Kafka o el registro caídos, sujeto sin registrar). Se reintenta **sin límite** y las filas siguientes de esa tabla esperan |
| Abandonada | `ultimo_error` empieza con `Error permanente:` e `intentos` llegó al máximo | el contenido no cumple el esquema. No se reintenta y no frena a las demás |

Para ver lo pendiente:

```
docker compose exec postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT id, tipo_evento, intentos, ultimo_error, creado_en FROM notificaciones.outbox WHERE publicado_en IS NULL ORDER BY creado_en"'
```

Una fila abandonada se vuelve a intentar poniendo `intentos` en cero, después de corregir su contenido:

```sql
UPDATE notificaciones.outbox SET intentos = 0, ultimo_error = NULL WHERE id = '<id>';
```

Para leer lo publicado en un tópico:

```
docker compose exec -e SCHEMA_REGISTRY_HEAP_OPTS="-Xms32m -Xmx160m" schema-registry \
  kafka-avro-console-consumer --bootstrap-server kafka:9092 --topic boleto-emitido --from-beginning \
  --formatter-property schema.registry.url=http://localhost:8081 \
  --formatter-property print.key=true --formatter-property print.headers=true \
  --formatter-property headers.deserializer=org.apache.kafka.common.serialization.StringDeserializer \
  --key-deserializer org.apache.kafka.common.serialization.StringDeserializer
```

### Variables del publicador

| Variable | Valor por defecto | Qué es |
|---|---|---|
| `TICKETERA_EVENTOS_SERVIDORES` | `127.0.0.1:<KAFKA_PUERTO>` (19092) | Servidores de Kafka |
| `TICKETERA_EVENTOS_REGISTRO_URL` | `http://127.0.0.1:<SCHEMA_REGISTRY_PUERTO>` (18081) | Schema Registry |
| `TICKETERA_EVENTOS_INTERVALO` | `1000ms` | Pausa entre un ciclo y el siguiente |
| `TICKETERA_EVENTOS_LOTE` | `50` | Filas por tabla en cada ciclo |
| `TICKETERA_EVENTOS_MAXIMO_INTENTOS` | `20` | Intentos antes de abandonar una fila con error permanente |
| `TICKETERA_EVENTOS_REFRESCO_TABLAS` | `30s` | Cada cuánto se buscan tablas nuevas |
| `TICKETERA_EVENTOS_TIEMPO_ENVIO` | `5s` | Espera máxima de un envío |

No están en `.env.example` a propósito: **una variable definida y vacía reemplaza al valor por defecto** y el monolito no arranca. Agrégalas solo con un valor, y solo sirven al ejecutar fuera de Compose.

## Notificaciones y esquemas de eventos

`nucleo-operacion/` contiene Notificaciones: emite el boleto con su código QR, lo guarda en `notificaciones.boletos` y deja el evento `BoletoEmitido` en su Outbox. Todavía no tiene servicio gRPC ni quien lo llame; lo hará Órdenes.

`avro/` tiene un esquema por evento. El contenedor `esquemas-avro` los registra en cada `docker compose up` sin crear versiones nuevas si no cambiaron, y el empaquetado copia los mismos archivos dentro del jar. Para registrarlos a mano: `docker compose run --rm esquemas-avro`.

## Prueba de humo

`scripts/prueba_humo.sh` comprueba, contra un monolito en marcha, la salud sin token, el rechazo sin token, la cartelera con los tres usuarios de prueba y el `x-correlation-id`. Sale con un código distinto de cero si algo falla.

```
./scripts/prueba_humo.sh
MONOLITO_DIRECCION=127.0.0.1:9090 ./scripts/prueba_humo.sh
```

Por defecto usa `127.0.0.1:19090`, el monolito de Compose. Los tokens quedan en una carpeta temporal privada que se borra al terminar.

## Seguridad

Las llamadas gRPC exigen un token JWT de Keycloak en la metadata `authorization: Bearer <token>`. La única excepción es el servicio de salud (`grpc.health.v1.Health`), que es público.

Antes de levantar Keycloak, define en tu `.env` la variable `KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA`: es la contraseña de los usuarios de prueba y Compose no arranca sin ella.

### Variables de seguridad

| Variable | Valor por defecto | Qué es |
|---|---|---|
| `TICKETERA_SEGURIDAD_EMISOR` | `http://localhost:<KEYCLOAK_PUERTO>/realms/ticketera` | Valor exacto que debe traer `iss` |
| `TICKETERA_SEGURIDAD_JWKS_URI` | `http://127.0.0.1:<KEYCLOAK_PUERTO>/realms/ticketera/protocol/openid-connect/certs` | Dirección de las llaves públicas |
| `TICKETERA_SEGURIDAD_AUDIENCIA` | `ticketera-monolito` | Valor que debe contener `aud` |
| `TICKETERA_SEGURIDAD_JWKS_TIEMPO_LIMITE` | `500ms` | Límite para conectar y para leer al pedir las llaves |

`KEYCLOAK_PUERTO` vale `18180` si no se define. Para ejecutar el monolito en tu máquina no hace falta definir ninguna de las cuatro, y en Compose ya vienen puestas.

El emisor y las llaves se configuran por separado porque pueden estar en direcciones distintas. El token lleva la dirección pública de Keycloak (`localhost`), pero un proceso que corra dentro de la red de Compose no llega a Keycloak por esa dirección y tiene que pedir las llaves a `keycloak:8080`:

```
TICKETERA_SEGURIDAD_EMISOR=http://localhost:18180/realms/ticketera
TICKETERA_SEGURIDAD_JWKS_URI=http://keycloak:8080/realms/ticketera/protocol/openid-connect/certs
```

Dos cuidados:

- Si cambias `KEYCLOAK_HOSTNAME`, define también `TICKETERA_SEGURIDAD_EMISOR` con esa dirección seguida de `/realms/ticketera`. El valor por defecto solo sigue al puerto.
- Estas variables no están en `.env.example` a propósito: una variable definida y vacía reemplaza al valor por defecto y el monolito no arranca. Agrégalas a tu `.env` solo con un valor.

Las llaves se piden al primer uso, así que el monolito arranca aunque Keycloak todavía no responda.

### Qué se comprueba en cada llamada

1. Si el método es del servicio de salud, pasa sin mirar el token.
2. Se autentica: firma RS256 con las llaves del JWKS, `iss` igual al emisor, `aud` que contenga la audiencia, `exp` obligatorio, `nbf` si viene y `sub` obligatorio. La vigencia tiene un margen de 60 segundos para tolerar relojes desajustados.
3. Se autoriza: los roles de `realm_access.roles` contra la matriz de permisos.

| Respuesta | `reason` | Cuándo |
|---|---|---|
| `UNAUTHENTICATED` | `TOKEN_INVALIDO` | Falta `authorization`, no usa `Bearer`, el token no se acepta o no se pudieron obtener las llaves |
| `PERMISSION_DENIED` | `PERMISO_DENEGADO` | El token es válido pero ningún rol permite el método |

Las dos respuestas llevan un `google.rpc.ErrorInfo` con `domain` `ticketera.v1`. La autenticación va primero: sin un token válido siempre se responde `UNAUTHENTICATED`, exista o no el método en la matriz.

Cada rechazo queda en los registros, sin el token:

- `WARN` con el método y la categoría (`FIRMA`, `EMISOR`, `AUDIENCIA`, `VENCIDO`, `MALFORMADO` o `JWKS_INALCANZABLE`) cuando falla la autenticación.
- `WARN` con el método, el `sub` y los roles cuando falta permiso.
- `ERROR` con la dirección del JWKS cuando no se pueden obtener las llaves.

### Matriz de permisos

| Método | `comprador` | `organizador-staff` | `administrador` |
|---|---|---|---|
| `ticketera.v1.CatalogoService/ListarEventos` | Sí | Sí | Sí |
| `ticketera.v1.InventarioService/ObtenerDisponibilidad` | Sí | Sí | Sí |
| `ticketera.v1.InventarioService/ReservarAsiento` | Sí | No | No |
| `ticketera.v1.OrdenesService/CrearOrden` | Sí | No | No |
| `ticketera.v1.OrdenesService/ConsultarOrden` | Sí | Sí | Sí |
| `ticketera.v1.BoletosService/ValidarBoleto` | No | Sí | No |

Un método que no está en la matriz se rechaza aunque el token sea válido; eso incluye la reflexión de gRPC. En `ConsultarOrden`, que cada persona vea solo sus órdenes lo tiene que aplicar el servicio.

La matriz está en un solo lugar, la clase `MatrizDePermisos`. Al agregar un `rpc` hay que darle una entrada; una prueba falla si a alguno de los métodos de Catálogo, Inventario, Órdenes o Boletos le falta.

### Cómo ve un servicio al usuario

El interceptor deja el usuario autenticado en el `Context` de gRPC:

```java
PrincipalAutenticado principal = ContextoDeSeguridad.principalActual().orElseThrow();
String comprador = principal.sub();
```

El contexto acompaña al hilo que atiende la llamada: si el trabajo pasa a otro hilo, lee el usuario antes. Un interceptor global propio debe tener un `@Order` mayor que `InterceptorDeSeguridad.ORDEN` para correr después de la autenticación.

### Realm y usuarios de prueba

Keycloak importa el realm `ticketera` desde `keycloak/import/ticketera-realm.json` al arrancar. Los access token duran 5 minutos.

| Usuario | Rol |
|---|---|
| `comprador1` | `comprador` |
| `organizador1` | `organizador-staff` |
| `admin1` | `administrador` |

Los tres usan la contraseña de `KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA`. Escríbela con los mismos cuidados que las demás contraseñas y sin barra invertida (`\`).

El realm no guarda la contraseña: tiene el marcador `${KEYCLOAK_CONTRASENA_USUARIOS_PRUEBA}`, y Compose le pasa esa variable al contenedor de Keycloak. Al importar, Keycloak reemplaza los marcadores `${VARIABLE}` por el valor de la variable de entorno (ver "Using Environment Variables within the Realm Configuration Files" en https://www.keycloak.org/server/importExport). El archivo se llama `ticketera-realm.json`, como exige la convención `<realm>-realm.json` de la importación al arrancar.

El cliente `ticketera-web` es público y solo permite código de autorización con PKCE (S256), que es obligatorio; el inicio de sesión enviando usuario y contraseña al endpoint de tokens está desactivado.

**Keycloak no vuelve a importar un realm que ya existe.** Un cambio en el archivo del realm o en la contraseña de prueba no se aplica solo. Hay dos formas de reimportar.

Borrar solo el realm `ticketera` desde la consola de administración (`http://localhost:18180`, con `KEYCLOAK_ADMIN_USUARIO`) y recrear el contenedor:

```
docker compose up -d --force-recreate keycloak
```

O vaciar la base de Keycloak, que borra **todos** sus datos y no toca la base de los módulos:

```
docker compose stop keycloak
docker compose exec postgres sh -c 'dropdb -U "$POSTGRES_USER" "$KEYCLOAK_BASE" && createdb -U "$POSTGRES_USER" -O "$KEYCLOAK_BASE_USUARIO" "$KEYCLOAK_BASE"'
docker compose up -d --force-recreate keycloak
```

En ambos casos los usuarios quedan con un `sub` nuevo.

### Pedir un token

`scripts/token_usuario.py` inicia sesión con PKCE y muestra `sub`, `iss`, `aud`, el tiempo que le queda, el comienzo del `kid` y los roles. No imprime el token. Necesita Python 3.9 o posterior en Linux o macOS, y toma la contraseña de la variable de entorno o, si no está, del `.env`.

```
./scripts/token_usuario.py comprador1
./scripts/token_usuario.py comprador1 --guardar ~/token_comprador
```

Con `--guardar`, el access token queda en un archivo que solo tú puedes leer. La ruta tiene que estar fuera del repositorio.

### Llamar con grpcurl

Con el monolito arrancado, el puerto de gRPC acepta llamadas: `19090` en Compose y `9090` al ejecutarlo en tu máquina (los ejemplos usan este). Como la reflexión está rechazada, se le indican los contratos con `-import-path` y `-proto`.

Salud, sin token:

```
grpcurl -plaintext -import-path proto -proto health.proto \
  127.0.0.1:9090 grpc.health.v1.Health/Check
```

Listar eventos:

```
./scripts/token_usuario.py comprador1 --guardar ~/token_comprador

grpcurl -plaintext -import-path proto -proto catalogo.proto \
  -H "authorization: Bearer $(cat ~/token_comprador)" \
  127.0.0.1:9090 ticketera.v1.CatalogoService/ListarEventos
```

Reservar un asiento. El evento necesita sus asientos en `inventario.asientos_evento`: si no los tiene, la reserva responde `NOT_FOUND`.

```
grpcurl -plaintext -import-path proto -proto inventario.proto \
  -H "authorization: Bearer $(cat ~/token_comprador)" \
  -d '{"evento_id": "<evento>", "asiento_id": "<asiento>", "request_id": "<uuid>"}' \
  127.0.0.1:9090 ticketera.v1.InventarioService/ReservarAsiento
```

El mismo `ReservarAsiento` con el token de `organizador1` responde `PERMISSION_DENIED`. En los errores, `grpcurl` muestra el detalle `ErrorInfo` codificado en base64 porque no tiene su definición. El token vence a los 5 minutos: si empiezas a recibir `UNAUTHENTICATED`, pide otro.

Crear la orden de esa reserva y consultarla. Repetir `CrearOrden` con la misma reserva devuelve la misma orden; el total lo pone Catálogo según la zona del asiento:

```
grpcurl -plaintext -import-path proto -proto ordenes.proto \
  -H "authorization: Bearer $(cat ~/token_comprador)" \
  -d '{"reserva_id": "<reserva>", "clave_idempotencia": "<uuid>"}' \
  127.0.0.1:9090 ticketera.v1.OrdenesService/CrearOrden

grpcurl -plaintext -import-path proto -proto ordenes.proto \
  -H "authorization: Bearer $(cat ~/token_comprador)" \
  -d '{"orden_id": "<orden>"}' \
  127.0.0.1:9090 ticketera.v1.OrdenesService/ConsultarOrden
```

Con una reserva vencida, `CrearOrden` responde `FAILED_PRECONDITION` (`RESERVA_NO_VIGENTE`); la orden de otro comprador responde `NOT_FOUND`.

Con Pagos en `APROBAR`, la Saga completa la orden en uno o dos segundos: `ConsultarOrden` pasa a `ESTADO_ORDEN_COMPLETADA` con `boletoId` y `codigoQr`. Cómo avanza y cómo se compensa está en `nucleo-aplicacion/README.md`, sección "La Saga de compra".

### Simular fallas

`scripts/simular_fallas.sh` provoca fallas en el realm `ticketera` para ver cómo responde la plataforma, y las restaura. **Salvo `estado` y `--ayuda`, modifica el Keycloak en ejecución.** Usa la cuenta administradora dentro del contenedor, sin mostrarla, y necesita `python3`.

| Falla | Subcomandos | En un token pedido después |
|---|---|---|
| Quitar un rol | `rol-quitar USUARIO`, `rol-restaurar USUARIO` | `roles` queda vacío |
| Cambiar la audiencia | `audiencia-cambiar`, `audiencia-restaurar` | `aud` es `otra-audiencia` |
| Rotar la llave | `llave-rotar` y luego `llave-retirar` o `llave-restaurar` | `kid` distinto |

```
./scripts/simular_fallas.sh estado
./scripts/simular_fallas.sh rol-quitar comprador1
./scripts/token_usuario.py comprador1
./scripts/simular_fallas.sh rol-restaurar comprador1
```

Los tokens emitidos antes de un cambio de rol o de audiencia no cambian: siguen valiendo hasta que vencen. El `kid` es distinto en cada instalación y cambia al rotar o reimportar.

`llave-restaurar` vuelve a la llave original solo mientras exista. `llave-retirar` la borra para siempre; para partir de nuevo de un realm recién importado hay que reimportarlo.

### Pruebas de seguridad

`./mvnw test` prueba la validación de tokens, la matriz y el interceptor con llaves y un JWKS locales; no necesita que Keycloak esté levantado.

### Comportamiento conocido de las llaves

El monolito guarda las llaves del JWKS en memoria durante 5 minutos.

- Un token firmado con una llave nueva se acepta al instante: un `kid` desconocido hace que se vuelvan a pedir las llaves.
- Retirar una llave del JWKS tarda hasta 5 minutos en notarse, salvo que antes llegue un token con un `kid` nuevo o se reinicie el monolito.
- Si Keycloak deja de responder, los tokens ya emitidos se siguen aceptando hasta unos 5 minutos desde la última descarga, siempre que no hayan vencido. Después se responde `UNAUTHENTICATED`.
- **Limitación:** no hay límite de frecuencia para volver a pedir las llaves. Cada token con un `kid` desconocido provoca una descarga, así que muchos tokens falsos generan carga en Keycloak.

## Catálogo

Catálogo guarda los lugares, sus zonas y asientos, y los eventos con el precio de cada zona. El dominio, los casos de uso y la persistencia están en `nucleo-plataforma/`; el servicio gRPC, en `monolito/src/main/java/ticketera/catalogo/adaptador/grpc/`.

### Qué devuelve ListarEventos

- **Todos** los eventos, sin filtrar por fecha: también aparecen los que ya pasaron.
- Ordenados por fecha ascendente; dos eventos con la misma fecha se ordenan por id.
- Cada evento trae su id, nombre, lugar, fecha y zonas. Las zonas van de mayor a menor precio.
- Los precios van en quetzales (`GTQ`), en centavos y sin decimales: `80000` es Q800.00. `grpcurl` muestra `centavos` entre comillas porque es un `int64`.
- Si no hay eventos, responde una lista vacía, no un error.
- La fecha es un `Timestamp`, así que se muestra en UTC.

Cualquier falla inesperada responde `INTERNAL` con `reason` `ERROR_INTERNO`, sin detalles de la causa; el detalle queda en los registros del monolito.

### Datos de ejemplo

Las migraciones cargan dos lugares, seis zonas, cuatro eventos y 1,072 asientos. Los ids son fijos, iguales en cualquier instalación.

| Lugar | Id |
|---|---|
| Estadio Central | `cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb` |
| Estadio Mayor | `b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e` |

| Zona | Id | Sección | Filas | Asientos por fila |
|---|---|---|---|---|
| Palco | `b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d` | P | 2 | 6 |
| Platea | `f1e2ab8e-4a3f-4821-8e59-a8c7c0d1aaa7` | A | 3 | 10 |
| General | `c090b8f3-9ffa-49c1-a14f-b0172a3f3d96` | G | 2 | 15 |
| Palco (Estadio Mayor) | `cf845a3c-a1fc-4388-b6ee-f1381dcbd19e` | P | 10 | 10 |
| Platea (Estadio Mayor) | `e5a6e690-6293-4eaf-a541-2699ade21a24` | A | 15 | 20 |
| General (Estadio Mayor) | `15616211-1cc7-4445-81ad-073b0d836b6a` | G | 20 | 30 |

| Evento | Id | Hora de Guatemala (UTC-6) | En la respuesta (UTC) | Palco / Platea / General |
|---|---|---|---|---|
| Concierto de Apertura | `28034012-fc1d-45dd-b034-1b324758f0dc` | 13/02/2027 20:00 | `2027-02-14T02:00:00Z` | Q800 / Q350 / Q120 |
| Clásico Nacional | `723300cc-f860-46f3-a9d1-5ea9b7984ad2` | 20/03/2027 17:00 | `2027-03-20T23:00:00Z` | Q600 / Q250 / Q90 |
| Festival de Verano | `1c23c8a2-4555-4afe-84c0-bfdba7d0b67f` | 17/04/2027 15:00 | `2027-04-17T21:00:00Z` | Q700 / Q300 / Q150 |
| Final del Campeonato | `96c49eac-1aa8-4494-b853-af2c516d5aad` | 15/05/2027 20:00 | `2027-05-16T02:00:00Z` | Q700 / Q300 / Q120 |

El concierto cae en la noche del 13 de febrero en Guatemala, pero en UTC ya es el día 14.

Las filas y los asientos se numeran desde 1. El id de cada asiento se calcula en PostgreSQL a partir de su ubicación:

```
md5(concat_ws('|', lugar_id, zona_id, seccion, fila, numero))::uuid
```

Tiene forma de UUID, pero no lleva los bits de versión de la RFC 9562: un validador estricto puede rechazarlo.

Los asientos todavía no se exponen por gRPC. Catálogo los entrega a Inventario al arrancar (`SemillaDeInventario`) y, con Inventario como servicio aparte, los crea el modo `sembrar`. El caso de uso `ListarAsientosDeEvento` devuelve los del lugar en las zonas que el evento tiene a la venta.

### Tablas del esquema `catalogo`

| Tabla | Contenido | Claves |
|---|---|---|
| `lugar` | Recintos | `id` |
| `zona` | Divisiones de un lugar | `id`; nombre único por lugar |
| `evento` | Eventos con su lugar y fecha | `id` |
| `precio_evento_zona` | Moneda y centavos de cada zona en cada evento | `evento_id` y `zona_id` |
| `asiento` | Puestos físicos | `id`; único por lugar, zona, sección, fila y número |

La zona de un asiento tiene que ser del mismo lugar que el asiento.

### Probarlo con grpcurl

Con la infraestructura arriba y el monolito arrancado, desde esta carpeta:

```
./scripts/token_usuario.py comprador1 --guardar ~/token_comprador

grpcurl -plaintext -import-path proto -proto catalogo.proto \
  -H "authorization: Bearer $(cat ~/token_comprador)" \
  127.0.0.1:9090 ticketera.v1.CatalogoService/ListarEventos
```

Responde los cuatro eventos con cualquiera de los usuarios de prueba (`comprador1`, `organizador1` o `admin1`). Sin la cabecera `authorization` responde `Unauthenticated`.

### Dirección y puerto de escucha

Fuera de Compose el servidor gRPC escucha por defecto en `127.0.0.1:9090`, así que solo acepta llamadas de tu máquina (en Compose se publica en `127.0.0.1:19090`). Se cambia con `SPRING_GRPC_SERVER_ADDRESS` y `SPRING_GRPC_SERVER_PORT`, cargadas igual que las demás variables:

```
SPRING_GRPC_SERVER_ADDRESS=0.0.0.0 java -jar monolito/target/monolito-0.1.0-SNAPSHOT.jar
```

El servidor no usa TLS: al abrirlo a otras máquinas, los tokens viajan sin cifrar.

## Observabilidad, idempotencia y salud

### Registros y correlación

La consola escribe un objeto JSON por línea (formato `logstash` de Spring Boot). Cuando la línea pertenece a una llamada o a un evento lleva el campo `correlationId`. Por ejemplo, una llamada sin un token válido deja estas dos:

```json
{"@timestamp":"2026-12-10T23:44:45.267633184-06:00","@version":"1","message":"Llamada sin autenticar a ticketera.v1.CatalogoService/ListarEventos [MALFORMADO]","logger_name":"ticketera.plataforma.seguridad.InterceptorDeSeguridad","thread_name":"grpc-default-executor-0","level":"WARN","level_value":30000,"correlationId":"humo-sin-token-1500864"}
{"@timestamp":"2026-12-10T23:44:45.333719981-06:00","@version":"1","message":"Llamada gRPC terminada","logger_name":"ticketera.plataforma.observabilidad.InterceptorDeCorrelacion","thread_name":"grpc-default-executor-0","level":"INFO","level_value":20000,"correlationId":"humo-sin-token-1500864","modulo":"catalogo","operacion":"ticketera.v1.CatalogoService/ListarEventos","resultado":"UNAUTHENTICATED","duracionMs":66}
```

- El id llega en la metadata `x-correlation-id`. Se acepta de 1 a 64 caracteres entre letras, números, `_`, `:` y `-`; si falta o no cumple, se genera un UUID.
- Se devuelve en la respuesta, también cuando la llamada se rechaza.
- Se guarda con el evento en la Outbox y viaja en el header `x-correlation-id` del mensaje Kafka.
- La línea de cierre de cada llamada y las del publicador llevan `modulo`, `operacion` y `resultado`, y `duracionMs` cuando hay algo que medir.
- Cada llamada gRPC que el servicio cierra escribe esa línea; si el servicio deja escapar una excepción, queda en su lugar un `ERROR` con la traza. Las de salud van en `DEBUG`, así que por defecto no se ven.
- Cada evento publicado escribe otra con `tabla`, `topico`, `clave`, `eventId`, `particion` y `offset`, sin el contenido del evento.

Para seguir un flujo, desde la llamada hasta la publicación de sus eventos, se filtra por su `correlationId`:

```bash
docker compose logs --no-log-prefix monolito | grep '"correlationId":"<id>"'
```

### Salud

La salud gRPC tiene dos servicios: `liveness` (el proceso responde) y `readiness` (además PostgreSQL).

### Idempotencia

Los consumidores de Kafka que se agreguen deduplican con Redis (`REDIS_HOST`, por defecto `127.0.0.1`; `REDIS_PUERTO`, por defecto `16379`). Todavía no hay ninguno.

Cómo usar estas piezas desde otro módulo: [docs/integracion-operacion.md](docs/integracion-operacion.md). Qué hacer cuando algo falla: [docs/troubleshooting.md](docs/troubleshooting.md).

## Pruebas contra el sistema en ejecución

Con `docker compose up -d` (monolito en `127.0.0.1:19090`) y el `.env` presente. Usan Docker para `grpcurl` y `k6`; `GRPC_DIRECCION` cambia la dirección.

```
./pruebas/sembrar_asientos.sh            # opcional: el monolito ya siembra al arrancar; respaldo manual de la semilla
./pruebas/flujo/flujo_compra.py          # flujo de compra; los servicios que no existan salen como BLOQUEADO
./pruebas/concurrencia/ejecutar.sh       # 200 solicitudes por el mismo asiento; guarda la evidencia en docs/evidencias/
./pruebas/concurrencia/completar_compra.py <carpeta>   # compra la reserva ganadora y verifica un solo boleto
./pruebas/venta-flash/ejecutar.sh        # 500 usuarios por 1,000 asientos durante 2 minutos, con auditoría y reporte (ver su README)
```

## Migraciones de base de datos

Cada módulo tiene su propio esquema en PostgreSQL: `catalogo`, `inventario`, `ordenes`, `pagos` y `notificaciones`. Al arrancar, el monolito ejecuta Flyway una vez por cada esquema que usa: con Inventario o Pagos como servicio aparte (`grpc`) quedan fuera y los migra cada servicio en su propia base.

- Las migraciones de un módulo van en el módulo que es dueño de ese esquema, en `src/main/resources/db/migration/<modulo>/` y con el nombre `V<n>__descripcion.sql`. Por ejemplo: `db/migration/catalogo/V1__crear_catalogo.sql`.
- El historial (`flyway_schema_history`) vive dentro del esquema de cada módulo, no en `public`.
- Una migración que ya se aplicó no se edita: cualquier cambio va en una migración nueva con el número siguiente.
- Si un módulo todavía no tiene migraciones, el arranque no falla.
- Los esquemas no los crea Flyway: los crea el script `infra/postgres/init/01-esquemas.sql`.
- La lista de módulos está en un solo lugar: la clase `ModulosDePersistencia`, en `monolito/src/main/java/ticketera/plataforma/configuracion/`. Para sumar un módulo nuevo agrégalo a esa lista y a `01-esquemas.sql`.

## Reiniciar desde cero

```
docker compose down -v
docker compose up -d
```

`down -v` borra los volúmenes de este proyecto (PostgreSQL, Kafka y Redis), así que se pierden sus datos. Solo afecta a los recursos de `ticketera_fase1`.

Los scripts de `infra/postgres/init/` **solo se ejecutan cuando el volumen de PostgreSQL está vacío**. Con un simple `docker compose down` los datos se conservan y esos scripts no vuelven a correr, así que un cambio en ellos solo se aplica después de `down -v`.
