# Plataforma Ticketera: fase 1

Un solo ejecutable (el monolito) que reúne varios módulos con arquitectura hexagonal. La infraestructura que necesita (PostgreSQL, Kafka, Schema Registry, Redis y Keycloak) se levanta con Docker Compose. El monolito **no** corre dentro de Compose: se compila y se ejecuta desde tu máquina.

## Qué hay en esta carpeta

| Ruta | Para qué sirve |
|---|---|
| `docker-compose.yml` | Infraestructura local, con el nombre de proyecto `ticketera_fase1` |
| `.env.example` | Plantilla de variables de entorno |
| `infra/postgres/init/` | Scripts que crean los esquemas y la base de Keycloak |
| `infra/kafka/topicos.txt` | Lista de tópicos que se crean al iniciar Kafka |
| `keycloak/import/` | Carpeta de los realms que Keycloak importa al arrancar |
| `monolito/` | Ejecutable único: arranque, configuración y pruebas de arquitectura |
| `nucleo-plataforma/` | Módulo de Catálogo |
| `proto/` | Contratos gRPC compartidos (ver `proto/README.md`) |

## Requisitos

- Docker con Docker Compose.
- JDK 21. No hace falta instalar Maven: el wrapper (`./mvnw`) descarga el que necesita la primera vez.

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

Los puertos ya traen su valor por defecto; cámbialos solo si alguno está ocupado en tu máquina.

Usa contraseñas **sin espacios** y sin caracteres como `$`, comillas (`"` o `'`) o `#`. Docker Compose y el shell los interpretan de forma especial y la contraseña llegaría cambiada.

El archivo `.env` está en `.gitignore` y no se sube al repositorio.

### KEYCLOAK_HOSTNAME (opcional)

Keycloak necesita una dirección pública fija para que el emisor (`iss`) de sus tokens no cambie según cómo se le acceda. Si no defines `KEYCLOAK_HOSTNAME`, se calcula sola como `http://localhost:<KEYCLOAK_PUERTO>`, así que sigue al puerto que elijas. Agrega la línea `KEYCLOAK_HOSTNAME=...` a tu `.env` solo si necesitas otra dirección, y escríbela como URL completa con puerto.

## Levantar la infraestructura

```
docker compose up -d
docker compose ps
```

Espera a que todos los servicios aparezcan como `healthy`. La primera vez Keycloak puede tardar un par de minutos porque crea su base. El contenedor `kafka-topicos` solo crea los tópicos y termina; no aparece en `docker compose ps` salvo que uses `docker compose ps -a`.

Todos los puertos se publican únicamente en `127.0.0.1`:

| Servicio | Puerto por defecto | Variable |
|---|---|---|
| PostgreSQL | 15432 | `POSTGRES_PUERTO` |
| Kafka (para el host) | 19092 | `KAFKA_PUERTO` |
| Schema Registry | 18081 | `SCHEMA_REGISTRY_PUERTO` |
| Redis | 16379 | `REDIS_PUERTO` |
| Keycloak | 18180 | `KEYCLOAK_PUERTO` |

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

## Compilar

```
./mvnw verify
```

Compila el monolito, genera las clases gRPC a partir de `proto/` y corre las pruebas. Las pruebas de migraciones usan Testcontainers; si no hay Docker disponible se omiten en lugar de fallar. Para armar solo el jar sin pruebas: `./mvnw -DskipTests package`.

## Ejecutar el monolito desde tu máquina

Con la infraestructura arriba y el jar compilado, carga el `.env` y arranca:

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

Si falta alguna de las obligatorias, el arranque se detiene con un mensaje como este:

```
APPLICATION FAILED TO START

Description:

Faltan variables de entorno obligatorias para conectar con PostgreSQL: POSTGRES_USUARIO

Action:

Defina esas variables de entorno, por ejemplo cargando el archivo .env, y vuelva a arrancar.
```

El servidor gRPC solo se activa cuando hay al menos un servicio registrado; mientras no haya ninguno, el monolito arranca sin abrir ese puerto. Más detalles en `proto/README.md`.

## Migraciones de base de datos

Cada módulo tiene su propio esquema en PostgreSQL: `catalogo`, `inventario`, `ordenes`, `pagos` y `notificaciones`. Al arrancar, el monolito ejecuta Flyway una vez por esquema.

- Las migraciones de un módulo van en el módulo que es dueño de ese esquema, en `src/main/resources/db/migration/<modulo>/` y con el nombre `V<n>__descripcion.sql`. Por ejemplo: `db/migration/catalogo/V1__crear_eventos.sql`.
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
