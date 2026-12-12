# Catálogo de eventos de dominio

Los esquemas están en [`../avro/`](../avro/), en el espacio de nombres `ticketera.eventos.v1`.

**Estado:** los seis esquemas se registran solos con `docker compose up`, y el publicador único de Plataforma ([ADR-006](adr/ADR-006-publicacion-de-eventos-con-relay-unico.md)) lleva a Kafka lo que dejan las Outbox. Los seis productores existen. Órdenes consume `pago-aprobado`, `pago-rechazado` y `reserva-expirada` con el grupo `ordenes-saga` ([ADR-003](adr/ADR-003-saga-orquestada.md)); los demás consumidores de la tabla no están implementados, porque la Saga no los necesita.

La Saga es **orquestada**: el coordinador vive en Órdenes, da cada orden por un puerto y recibe los resultados. Ningún módulo inicia un paso de la compra por haber visto un evento de otro.

| Evento | Tópico | Productor | Consumidores propuestos | Esquema |
|---|---|---|---|---|
| `ReservaCreada` | `reserva-creada` | Inventario | Ninguno obligatorio: Órdenes valida la reserva por puerto | [ReservaCreada.avsc](../avro/ReservaCreada.avsc) |
| `ReservaExpirada` | `reserva-expirada` | Inventario | Órdenes (marca la orden como expirada) | [ReservaExpirada.avsc](../avro/ReservaExpirada.avsc) |
| `OrdenCreada` | `orden-creada` | Órdenes | Ninguno obligatorio: el cobro lo pide el orquestador por puerto | [OrdenCreada.avsc](../avro/OrdenCreada.avsc) |
| `PagoAprobado` | `pago-aprobado` | Pagos | Órdenes, la Saga (confirma la reserva y pide el boleto) | [PagoAprobado.avsc](../avro/PagoAprobado.avsc) |
| `PagoRechazado` | `pago-rechazado` | Pagos | Órdenes, la Saga (compensa: libera el asiento) | [PagoRechazado.avsc](../avro/PagoRechazado.avsc) |
| `BoletoEmitido` | `boleto-emitido` | Notificaciones | Ninguno obligatorio: el orquestador recibe el boleto como respuesta de `EmitirBoleto` y completa la orden con él | [BoletoEmitido.avsc](../avro/BoletoEmitido.avsc) |

## Órdenes de la Saga

Viajan por puertos en proceso; no son eventos adicionales.

| Paso | El orquestador pide | A |
|---|---|---|
| Validar la reserva | `obtenerVigente` | Inventario |
| Cobrar | `CobrarOrden`; el resultado vuelve como `PagoAprobado` o `PagoRechazado` | Pagos |
| Vender el asiento | `confirmar` | Inventario |
| Emitir el boleto, solo si quedó `CONFIRMADA` | `EmitirBoleto` | Notificaciones |
| Compensar un rechazo | `liberar` | Inventario |
| Compensar un pago tardío | `RevertirPago` y `liberar` | Pagos e Inventario |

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
| Header `eventId` | El publicador repite el `eventId` en un header, para deduplicar sin deserializar el valor |
| Sujeto | `<tópico>-value` |
| Versión del esquema | La lleva Schema Registry en cada mensaje; la versión mayor está en el espacio de nombres (`v1`). No hay un campo `schemaVersion` en el payload |
| Compatibilidad | `BACKWARD`: un campo nuevo necesita valor por defecto. Quitar o renombrar un campo es un evento nuevo |
| Entrega | Al menos una vez. Puede haber duplicados; no se promete exactamente una vez de extremo a extremo |
| Datos sensibles | Ningún evento lleva tokens, correos ni el código QR del boleto. `compradorId` es el `sub` del JWT |

## Registrar los esquemas

`docker compose up` ejecuta el contenedor de un solo uso `esquemas-avro`. Para repetirlo (no crea versiones nuevas si nada cambió):

```
docker compose run --rm esquemas-avro
curl http://127.0.0.1:18081/subjects
```
