# ADR-006: Publicación de eventos con un publicador único sobre una Outbox por esquema

- **Estado:** aceptado (revisado por el equipo el 2026-12-12)
- **Fecha:** 2026-12-10

## Contexto

Los módulos avisan de lo que pasa con eventos en Kafka. Guardar el cambio en PostgreSQL y publicar en Kafka son dos operaciones en dos sistemas: si una falla y la otra no, se pierde un evento o se anuncia algo que no ocurrió. Además, Kafka puede detenerse y el monolito se puede reiniciar en cualquier momento.

## Factores de decisión

1. **No perder eventos** aunque Kafka o el registro de esquemas estén caídos.
2. **Orden** entre los eventos de una misma compra.
3. **Límites de módulo:** cada uno escribe solo en su esquema.
4. **Poco código repetido** y fácil de diagnosticar con una consulta SQL.

## Alternativas consideradas

| Alternativa | Cómo funciona | A favor | En contra |
|---|---|---|---|
| **A. Publicar dentro del caso de uso** | guardar y enviar a Kafka en el mismo método | muy poco código | no es atómico; una caída entre los dos pasos pierde o inventa eventos |
| **B. Una sola tabla Outbox compartida** | todos los módulos insertan en la misma tabla | un solo lugar que leer | todos escriben en un esquema común y se rompe la separación |
| **C. Outbox por módulo con un publicador cada uno** | cada módulo trae su tarea de publicación | módulos autónomos | la misma lógica de reintentos escrita varias veces |
| **D. Outbox por módulo con un publicador único** | cada módulo inserta en su tabla y la plataforma las recorre todas | atómico, separado y con la lógica en un solo lugar | la plataforma lee y marca tablas de otros módulos |
| **E. Captura de cambios (Debezium)** | un conector lee el registro de PostgreSQL | sin consultas periódicas | otro servicio que operar y configurar |

## Decisión

Usar la **alternativa D**.

**Una tabla por esquema.** Cada módulo guarda su evento en `<modulo>.outbox` dentro de la misma transacción que el cambio de negocio. Todas las tablas tienen las mismas columnas.

**Un solo publicador** en `ticketera.plataforma.outbox`. Es la única excepción a la regla de no tocar tablas ajenas: solo lee la Outbox y marca su estado. Busca en `information_schema` qué módulos tienen tabla y lo vuelve a mirar cada 30 segundos, así un módulo nuevo entra sin cambiar el publicador.

**Orden por clave.** La clave del mensaje es `reservaId`, así que los eventos de una compra caen en la misma partición de su tópico. El publicador envía fila por fila, de la más antigua a la más nueva, y espera la confirmación antes de seguir. Entre tópicos no hay orden garantizado.

**Dos clases de falla:**

| Falla | Ejemplos | Qué hace |
|---|---|---|
| Transitoria | Kafka caído o lento, registro caído o con error, sujeto sin registrar | suma el intento, guarda `ultimo_error`, corta el lote de esa tabla y reintenta **sin límite**; escribe un solo `ERROR` por ciclo |
| Permanente | el contenido no cumple el esquema Avro | suma el intento, guarda `ultimo_error` con el prefijo `Error permanente:` y sigue con las demás; al llegar a 20 intentos deja de reintentar y lo avisa |

El prefijo permite distinguirlas sin agregar columnas a las tablas de los módulos.

**Al menos una vez.** La fila se marca después de que el broker confirma. Si el proceso se cae en medio, se vuelve a enviar con el mismo `eventId` (que también va en un header), y los consumidores deduplican por él. El productor usa `acks=all` e idempotencia, y no registra esquemas.

**Sin duplicar trabajo.** Las filas se toman con `FOR UPDATE SKIP LOCKED` dentro de la transacción que luego las marca.

## Evidencia

Pruebas en `monolito/src/test/java/ticketera/plataforma/`:

- `PublicadorDeOutboxTest`: orden por fila, corte del lote, reintentos sin límite ante fallas de envío, abandono de un error permanente y un solo aviso por ciclo.
- `PendientesJdbcTest`, contra un PostgreSQL real: orden por antigüedad, `SKIP LOCKED` con dos conexiones, marcas, y un ciclo completo con la Outbox de Notificaciones.
- `ProductorKafkaAvroTest` y `ConversorDeEventosTest`: mensaje, configuración y conversión de los seis eventos.

Comprobaciones con la infraestructura local (2026-12-10):

- Con Kafka detenido, la fila más antigua pasó de 20 intentos y siguió pendiente, y las dos siguientes no se tocaron. Al volver Kafka se publicaron las tres, en orden y sin repetirse.
- Una fila con un campo faltante quedó abandonada tras 20 intentos sin frenar a las demás.

## Consecuencias

- **Positivas:**
  - Una caída de Kafka solo atrasa los eventos.
  - El estado se ve con un `SELECT` sobre `publicado_en`, `intentos` y `ultimo_error`.
- **Negativas:**
  - Una falla de envío que nunca se resuelva (por ejemplo un sujeto sin registrar) frena las filas siguientes **de esa tabla** hasta que alguien la corrija.
  - Los eventos salen con un retraso de hasta un intervalo (1 s) y, como máximo, un lote de 50 filas por tabla en cada ciclo. Con más carga habrá que ajustar `lote` e `intervalo`.
  - El orden entre filas es el de `creado_en`, que es la hora de inicio de su transacción.
  - Está pensado para **una sola instancia**: con dos, `SKIP LOCKED` evita enviar la misma fila a la vez, pero no conserva el orden.
- **Para la Fase 2:** cada servicio extraído publica solo su propio esquema con la misma lógica.

## Seguimiento

- Órdenes ya consume `pago-aprobado`, `pago-rechazado` y `reserva-expirada` con `ConsumidorDeLaSaga`, deduplicando con Redis y con un efecto idempotente en PostgreSQL, como define el [ADR-005](ADR-005-idempotencia-de-consumidores.md).
- Para la Fase 2: medir cuánto se acumula en la tabla y definir cuándo borrar las filas ya publicadas.
