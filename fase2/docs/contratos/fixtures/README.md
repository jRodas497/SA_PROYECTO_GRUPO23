# Fixtures de los contratos de Inventario y de la Saga

Son datos de ejemplo para [inventario.md](../inventario.md) y [saga.md](../saga.md). Ningún archivo lleva tokens, contraseñas ni datos de personas.

## Archivos

| Carpeta | Archivo | Caso |
|---|---|---|
| `inventario/` | `reservar_ok.json` | reservar un asiento libre |
| `inventario/` | `reservar_asiento_ocupado.json` | otra solicitud por el mismo asiento |
| `inventario/` | `obtener_vigente.json` | consultar una reserva activa |
| `inventario/` | `confirmar_ok.json` | vender el asiento |
| `inventario/` | `confirmar_reserva_vencida.json` | confirmar cuando ya venció |
| `inventario/` | `liberar_repetido.json` | la segunda liberación de la misma reserva |
| `saga/` | `compra_aprobada.json` | flujo feliz |
| `saga/` | `pago_rechazado.json` | rechazo y liberación del asiento |
| `saga/` | `timeout_con_cobro.json` | sin respuesta, pero el cobro se hizo |
| `saga/` | `timeout_sin_cobro.json` | sin respuesta y sin cobro |
| `saga/` | `pago_tardio_reserva_expirada.json` | pago que llega con la reserva vencida |
| `saga/` | `evento_duplicado.json` | el mismo `PagoAprobado` dos veces |

## Qué pruebas los usan

| Archivos | Prueba |
|---|---|
| los seis de `inventario/` | `FixturesDeInventarioTest`, en el servicio: los ejecuta contra PostgreSQL real por los dos puertos, con el reloj fijo en `2027-01-15T18:00:00Z`. En `reservar_ok` solo se revisa la forma del `reservaId`, porque lo genera el servicio |
| `obtener_vigente`, `confirmar_ok`, `confirmar_reserva_vencida`, `liberar_repetido` | `ReservasEnInventarioRemotoTest`, en el monolito: el cliente llama a un servidor de prueba que responde lo que dice el archivo |
| `timeout_con_cobro`, `timeout_sin_cobro` | `CobrosEnPagosRemotoTest`, en el monolito: una prueba por archivo. El cliente de Pagos llama a un servidor de prueba que responde las llamadas de Pagos del archivo (cobrar y consultar) y la prueba revisa que las llamadas lleguen en ese orden y con la solicitud del archivo. No revisa las transiciones de `saga_pasos` |
| los otros cuatro de `saga/` | ninguna prueba los lee todavía |

## Forma de una llamada

Los archivos de `inventario/` tienen una sola llamada.

| Campo | Contenido |
|---|---|
| `caso` | nombre del archivo sin extensión |
| `metodo` | paquete, servicio y método |
| `cabeceras` | metadata gRPC, sin `authorization` |
| `solicitud` | mensaje de entrada |
| `respuesta` | mensaje de salida, cuando la llamada termina bien |
| `error` | en lugar de `respuesta`: `codigo` gRPC y, si el servicio la envía, `reason` |

## Forma de una secuencia de la Saga

| Campo | Contenido |
|---|---|
| `caso` | nombre del archivo sin extensión |
| `pasos` | llamadas y eventos, en el orden en que empiezan |
| `transiciones` | renglones esperados en `saga_pasos`: `desde`, `hacia`, `motivo` |
| `estadoFinal` | estado interno de la orden |

Cada paso es una llamada, con los campos de la tabla anterior, o un evento:

| Campo de un evento | Contenido |
|---|---|
| `topico` | tópico de Kafka |
| `cabeceras` | `eventId` y `x-correlation-id` |
| `mensaje` | los campos del esquema Avro |

En `pago_rechazado.json`, además de las transiciones, se espera que `liberacion_pendiente` quede apagada.

## Cómo se escriben los valores

- **Mensajes gRPC:** mapeo JSON de Protobuf. Nombres en `lowerCamelCase`, enums como texto, `int64` como texto (`"80000"`) y las fechas en RFC 3339.
- **Mensajes de eventos:** los tipos del esquema Avro, igual que en la Outbox. `occurredAt` y `montoCentavos` son **números**.

## Identificadores

| Dato | Valor |
|---|---|
| Evento de ejemplo | `28034012-fc1d-45dd-b034-1b324758f0dc` |
| Zona Palco, a `GTQ` 800.00 (`80000` centavos) | `b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d` |
| Asientos | Palco, fila 1, números 1 a 6, uno por cada caso de la Saga |
| Comprador | `55555555-5555-4555-8555-555555555555` |
| Órdenes | `10000000-0000-4000-8000-00000000000N`, con `N` del 1 al 6 |
| Reservas | la de `compra_aprobada` es `22222222-2222-4222-8222-222222222222`; las demás, `20000000-0000-4000-8000-00000000000N` |

Las órdenes son distintas de las del [contrato de Pagos](../pagos.md), que usan otro monto y darían `COBRO_DISTINTO`.

Los valores de `reservaId`, `ordenId`, `pagoId`, `eventId`, las fechas, el boleto y el QR los genera cada servicio. Contra un sistema real se comparan la forma y los estados, no esos valores.

## Probar una llamada con grpcurl

El token se lee de la variable de entorno `TOKEN` y la dirección de `DIRECCION`. Con `-expand-headers` y comillas simples, el token no aparece en la lista de procesos. Desde la raíz del repositorio:

```bash
# TOKEN y DIRECCION tienen que estar exportadas antes
python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin)["solicitud"]))' \
  < fase2/docs/contratos/fixtures/inventario/reservar_ok.json |
grpcurl -plaintext -import-path fase2/proto -proto inventario.proto \
  -expand-headers -H 'authorization: Bearer ${TOKEN}' \
  -H 'x-correlation-id: fixture-reservar-1' \
  -d @ "$DIRECCION" ticketera.v1.InventarioService/ReservarAsiento
```

Las llamadas a `InventarioInternoService` van al puerto interno y no llevan `authorization`. Su `.proto` es [inventario_interno.proto](../../../proto/inventario_interno.proto), el mismo de la sección 3 de [inventario.md](../inventario.md).
