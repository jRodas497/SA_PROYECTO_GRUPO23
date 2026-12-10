# Catálogo de eventos de dominio

Los esquemas están en [`../avro/`](../avro/), en el espacio de nombres `ticketera.eventos.v1`.

**Estado:** los seis esquemas se registran solos con `docker compose up`. De los productores, solo Notificaciones está integrado en `develop`; Inventario está en la rama `feature/inventario-nucleo`; Órdenes y Pagos no existen todavía. No hay aún un publicador que lleve las Outbox a Kafka. Los consumidores de la tabla son la **propuesta** a acordar con Aplicación y Plataforma.

| Evento | Tópico | Productor | Consumidores propuestos | Esquema |
|---|---|---|---|---|
| `ReservaCreada` | `reserva-creada` | Inventario | Órdenes | [ReservaCreada.avsc](../avro/ReservaCreada.avsc) |
| `ReservaExpirada` | `reserva-expirada` | Inventario | Órdenes (marca la orden como expirada) | [ReservaExpirada.avsc](../avro/ReservaExpirada.avsc) |
| `OrdenCreada` | `orden-creada` | Órdenes | Pagos (inicia el cobro) | [OrdenCreada.avsc](../avro/OrdenCreada.avsc) |
| `PagoAprobado` | `pago-aprobado` | Pagos | Órdenes (confirma la reserva y pide el boleto) | [PagoAprobado.avsc](../avro/PagoAprobado.avsc) |
| `PagoRechazado` | `pago-rechazado` | Pagos | Órdenes (compensa: libera el asiento) | [PagoRechazado.avsc](../avro/PagoRechazado.avsc) |
| `BoletoEmitido` | `boleto-emitido` | Notificaciones | Órdenes (completa la orden) | [BoletoEmitido.avsc](../avro/BoletoEmitido.avsc) |

## Campos

Todos llevan `eventId`, `occurredAt` (milisegundos UTC) y `reservaId`.

| Evento | Campos propios |
|---|---|
| `ReservaCreada` | `eventoId`, `asientoId`, `zonaId`, `compradorId`, `expiresAt` |
| `ReservaExpirada` | `eventoId`, `asientoId`, `compradorId` |
| `OrdenCreada` | `ordenId`, `eventoId`, `asientoId`, `compradorId`, `montoCentavos`, `moneda` |
| `PagoAprobado` | `ordenId`, `pagoId`, `montoCentavos`, `moneda` |
| `PagoRechazado` | `ordenId`, `pagoId`, `motivo` (`TARJETA_RECHAZADA`, `FONDOS_INSUFICIENTES`, `DESCONOCIDO`) |
| `BoletoEmitido` | `ordenId`, `boletoId`, `eventoId`, `asientoId`, `compradorId` |

## Convenciones

| Tema | Regla |
|---|---|
| Clave Kafka | `reservaId`: todos los eventos de una compra comparten clave, así que dentro de un tópico llegan en orden. Entre tópicos no hay orden garantizado |
| `eventId` | Es el `id` de la fila de la Outbox. Un reintento del publicador envía el mismo, y por él deduplican los consumidores |
| Correlación | Header Kafka `x-correlation-id`, tomado de la columna `correlation_id` de la Outbox. No va en el payload |
| Sujeto | `<tópico>-value` |
| Compatibilidad | `BACKWARD`: un campo nuevo necesita valor por defecto. Quitar o renombrar un campo es un evento nuevo |
| Entrega | Al menos una vez. Puede haber duplicados; no se promete exactamente una vez de extremo a extremo |
| Datos sensibles | Ningún evento lleva tokens, correos ni el código QR del boleto. `compradorId` es el `sub` del JWT |

## Registrar los esquemas

`docker compose up` ejecuta el contenedor de un solo uso `esquemas-avro`. Para repetirlo (no crea versiones nuevas si nada cambió):

```
docker compose run --rm esquemas-avro
curl http://127.0.0.1:18081/subjects
```
