# Cómo conectar tu módulo con lo de Operación

## Órdenes: emitir el boleto

Llama a `EmitirBoleto` **solo después** de que `GestionReservas.confirmar` devuelva `CONFIRMADA`.

```java
var resultado = emitirBoleto.ejecutar(new EmitirBoleto.CompraConfirmada(
        ordenId, reservaId, eventoId, asientoId, compradorId));
resultado.boleto().boletoId();   // campo boleto_id de la Orden
resultado.boleto().codigoQr();   // campo codigo_qr de la Orden
```

Es idempotente: si la Saga lo repite, devuelve el mismo boleto con `nuevo() == false`. Para `ConsultarOrden` usa `ConsultarBoleto.porOrden(ordenId)`. Los beans ya existen (`ConfiguracionDeNotificaciones`).

La Saga guarda el `correlationId` junto a su estado. Al reanudar un paso fuera de la petición original (reintento o reinicio) ábrelo de nuevo, para que los registros y la Outbox conserven el mismo:

```java
try (var ambito = Correlacion.abrir(saga.correlationId())) {
    // siguiente paso de la Saga
}
```

## Pagos: lo que necesitan las pruebas

El cobro simulado tiene que poder configurarse para tres comportamientos: aprobar, rechazar y aprobar **tarde** (después de los 10 minutos de la reserva). Cada cobro aprobado deja un solo `PagoAprobado` en `pagos.outbox`; las pruebas cuentan esas filas para detectar cobros duplicados.

## Cualquier consumidor de Kafka

```java
try (var ambito = CorrelacionKafka.abrir(mensaje.headers())) {
    consumidorIdempotente.procesar("ordenes", eventId, () -> miCasoDeUso.ejecutar(...));
}
consumer.commitSync();   // solo si procesar no lanzó excepción
```

El efecto tiene que ser idempotente en PostgreSQL: Redis puede estar vacío.

## Inventario, Órdenes y Pagos: la Outbox

Pasa `Correlacion::actual` como proveedor del id de correlación:

```java
new OutboxJdbc(jdbc, Correlacion::actual)
```

Los campos del payload tienen que coincidir con el `.avsc` de [`../avro/`](../avro/). Los de Inventario ya coinciden.

## Plataforma: el publicador (relay) de las Outbox

- Lee `<esquema>.outbox WHERE publicado_en IS NULL ORDER BY creado_en`.
- Serializa `payload` con el sujeto `<topico>-value` y usa `clave` como clave del mensaje.
- Agrega el header con `CorrelacionKafka.escribir(record.headers(), correlationId)`.
- Llena `publicado_en` solo cuando el broker confirma; si falla, suma `intentos` y guarda `ultimo_error`.

## Plataforma: Dockerfile y Compose

El monolito dentro de Compose necesita, además de lo de PostgreSQL y Keycloak: `REDIS_HOST=redis`, `REDIS_PUERTO=6379` y `SPRING_GRPC_SERVER_ADDRESS=0.0.0.0`.

El healthcheck del contenedor debe consultar `grpc.health.v1.Health/Check` con `{"service":"readiness"}`.

## Registros

Usa los campos `modulo`, `operacion` y `resultado`; el `correlationId` se agrega solo.

```java
LOG.atInfo().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "confirmar")
        .addKeyValue("resultado", "OK").log("Orden confirmada");
```

Nunca registres tokens, contraseñas ni el código QR.
