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

Un módulo nuevo no tiene que registrar nada para publicar: el publicador único de Plataforma ([ADR-006](adr/ADR-006-publicacion-de-eventos-con-relay-unico.md)) encuentra solo la tabla `<esquema>.outbox` en menos de 30 segundos. Basta con que la tabla tenga las mismas columnas que las demás y que `tipo_evento` y `topico` sean los del [catálogo](catalogo-eventos.md). El mensaje sale con los headers `x-correlation-id` y `eventId`.

## Plataforma: semilla del inventario

Lista. `SemillaDeInventario` (en `ticketera.plataforma.configuracion`) recorre en cada arranque los eventos de Catálogo y llama a `InicializarAsientos.ejecutar(eventoId, asientos)` con sus asientos. Corre después de las migraciones y antes de que el servidor gRPC acepte llamadas, y es idempotente: un asiento que ya existe no cambia. Deja una línea por evento con `operacion=sembrarAsientos`. Se apaga con `ticketera.inventario.semilla.habilitada=false`. [`pruebas/sembrar_asientos.sh`](../pruebas/sembrar_asientos.sh) queda como respaldo manual con el mismo `INSERT ... ON CONFLICT DO NOTHING`.

## Registros

Usa los campos `modulo`, `operacion` y `resultado`; el `correlationId` se agrega solo.

```java
LOG.atInfo().addKeyValue("modulo", "ordenes").addKeyValue("operacion", "confirmar")
        .addKeyValue("resultado", "OK").log("Orden confirmada");
```

Nunca registres tokens, contraseñas ni el código QR.
