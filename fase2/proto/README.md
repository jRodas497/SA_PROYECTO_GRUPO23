# Contratos Protobuf

Definiciones compartidas de los servicios gRPC de la plataforma. Todos los servicios viven en el paquete `ticketera.v1` y los identificadores viajan como `string` (UUID).

## Archivos

| Archivo | Contenido |
|---|---|
| `comun.proto` | Enumeraciones `EstadoAsiento` y `EstadoReserva`, y el mensaje `Dinero` |
| `catalogo.proto` | `CatalogoService.ListarEventos` |
| `inventario.proto` | `InventarioService.ObtenerDisponibilidad` y `ReservarAsiento` |
| `ordenes.proto` | `OrdenesService.CrearOrden` y `ConsultarOrden`, y la enumeración `EstadoOrden` |
| `boletos.proto` | `BoletosService.ValidarBoleto`, para la entrada del evento (Fase 3) |
| `health.proto` | Protocolo estándar `grpc.health.v1`, solo como referencia para `grpcurl` y `ghz` |

`health.proto` no genera código: el plugin lo excluye de la compilación. Sirve para invocar `grpc.health.v1.Health/Check` desde herramientas externas que no usan reflexión.

## Generación de código

El módulo `monolito` lee los contratos desde `../proto` y genera las clases Java durante la compilación, en la fase `generate-sources`. El código generado queda en `monolito/target/` y no se versiona.

```
cd fase1
./mvnw -q verify
```

## Convención de nombres de enumeraciones

Todo valor de enumeración lleva como prefijo el nombre de la enumeración en mayúsculas, porque los valores de un enum comparten ámbito con el resto del paquete. El valor 0 de cada enumeración es `<PREFIJO>_NO_ESPECIFICADO` y nunca debe enviarse a propósito.

### Correspondencia con el dominio de Inventario

| Enumeración Protobuf | Valor Protobuf | Valor del dominio |
|---|---|---|
| `EstadoAsiento` | `ESTADO_ASIENTO_DISPONIBLE` | `EstadoAsiento.DISPONIBLE` |
| `EstadoAsiento` | `ESTADO_ASIENTO_RESERVADO` | `EstadoAsiento.RESERVADO` |
| `EstadoAsiento` | `ESTADO_ASIENTO_VENDIDO` | `EstadoAsiento.VENDIDO` |
| `EstadoReserva` | `ESTADO_RESERVA_ACTIVA` | `EstadoReserva.ACTIVA` |
| `EstadoReserva` | `ESTADO_RESERVA_CONFIRMADA` | `EstadoReserva.CONFIRMADA` |
| `EstadoReserva` | `ESTADO_RESERVA_LIBERADA` | `EstadoReserva.LIBERADA` |
| `EstadoReserva` | `ESTADO_RESERVA_EXPIRADA` | `EstadoReserva.EXPIRADA` |

`EstadoOrden` (`ESTADO_ORDEN_PENDIENTE_PAGO`, `ESTADO_ORDEN_EN_PROCESO`, `ESTADO_ORDEN_COMPLETADA`, `ESTADO_ORDEN_RECHAZADA`, `ESTADO_ORDEN_EXPIRADA`, `ESTADO_ORDEN_COMPENSADA`) es el estado público de una orden y todavía no tiene un tipo de dominio equivalente.

## Validar un boleto en la entrada

`ValidarBoleto` recibe el código del QR (`TKT1.<boletoId>.<secreto>`), el evento de esa puerta y un `escaneo_id` nuevo por cada lectura de la cámara. Los rechazos son respuestas normales, no errores gRPC, porque quien escanea tiene que actuar distinto en cada caso:

| `resultado` | Qué pasó | ¿Marca el boleto? |
|---|---|---|
| `ACEPTADO` | Primera lectura válida, o la misma lectura repetida (mismo `escaneo_id`) porque se perdió la respuesta | Sí, una vez |
| `YA_USADO` | Otra lectura ya lo había marcado; `usado_en` dice cuándo | No |
| `OTRO_EVENTO` | El boleto es real, pero de otro evento | No |
| `NO_RECONOCIDO` | El código no tiene el formato o su secreto no coincide. No se dice cuál de las dos cosas | No |

Marcar es un solo `UPDATE ... WHERE usado_en IS NULL`: si dos personas escanean el mismo boleto a la vez, solo una recibe `ACEPTADO`. Solo puede llamarlo el rol `organizador-staff`.

## Metadata de las llamadas

| Clave | Valor | Uso |
|---|---|---|
| `authorization` | `Bearer <jwt>` | Obligatoria en todos los métodos salvo los de `grpc.health.v1.Health`. El esquema `Bearer` se acepta sin distinguir mayúsculas. El comprador se obtiene del token y nunca del cuerpo de la petición |
| `x-correlation-id` | Identificador corto, por ejemplo un UUID | Opcional en la petición. Si falta, el servidor genera uno. Se devuelve en los metadata de la respuesta y se incluye en los registros |
| `traceparent` | [W3C Trace Context](https://www.w3.org/TR/trace-context/) | Opcional. Lo manda el cliente web, el mismo en toda la compra. Pagos lo continúa y lo pasa al header de Kafka; el monolito e Inventario todavía no |

Las claves de metadata de gRPC van en minúsculas. El `x-correlation-id` se acepta si tiene hasta 64 caracteres `A-Z a-z 0-9 _ : -`; cualquier otro valor se reemplaza por uno nuevo.

El id vuelve en las cabeceras de la respuesta; cuando la llamada se rechaza o el servicio responde con un error, vuelve en los trailers. En los registros JSON aparece como `correlationId`, y los eventos que se generen lo guardan en su Outbox y lo llevan en un header de Kafka.

## Puerto de gRPC

El monolito publica `CatalogoService`, `InventarioService`, `OrdenesService`, `BoletosService` y el servicio de salud. Una orden creada avanza sola por la Saga: `ConsultarOrden` la muestra en `EN_PROCESO` mientras se confirma el asiento y se emite el boleto, y al final en `COMPLETADA` con `boleto_id` y `codigo_qr`, o en `RECHAZADA`, `EXPIRADA` o `COMPENSADA`. `CrearOrden` devuelve la orden recién creada, sin QR.

Fuera de Compose escucha por defecto en `127.0.0.1`, puerto 9090; con Docker Compose se publica en `127.0.0.1:19090`. La dirección se cambia con la variable de entorno `SPRING_GRPC_SERVER_ADDRESS` (propiedad `spring.grpc.server.address`) y el puerto con `SPRING_GRPC_SERVER_PORT` (propiedad `spring.grpc.server.port`).

```
SPRING_GRPC_SERVER_PORT=9091 java -jar monolito/target/monolito-0.1.0-SNAPSHOT.jar
```

## Errores de dominio y códigos gRPC

Cada error se responde con un `google.rpc.Status` cuyo código gRPC sigue la tabla y cuyo detalle incluye un `google.rpc.ErrorInfo`. El campo `domain` lleva siempre el valor `ticketera.v1` y el campo `reason` es estable: los clientes deben decidir por `reason` y no por el texto del mensaje.

| Error de dominio | Código gRPC | `reason` | Cuándo ocurre |
|---|---|---|---|
| `ARGUMENTO_INVALIDO` | `INVALID_ARGUMENT` | `ARGUMENTO_INVALIDO` | Falta un campo obligatorio, un id supera el largo máximo o el formato es incorrecto |
| `NO_ENCONTRADO` | `NOT_FOUND` | `NO_ENCONTRADO` | El evento, el asiento, la reserva o la orden no existen |
| `ASIENTO_NO_DISPONIBLE` | `FAILED_PRECONDITION` | `ASIENTO_NO_DISPONIBLE` | El asiento ya está reservado o vendido |
| `RESERVA_NO_VIGENTE` | `FAILED_PRECONDITION` | `RESERVA_NO_VIGENTE` | La reserva expiró, fue liberada o ya no está activa |
| `INVENTARIO_NO_DISPONIBLE` | `UNAVAILABLE` | `INVENTARIO_NO_DISPONIBLE` | Inventario no respondió al crear la orden (sin respuesta, plazo vencido o saturado); el comprador puede reintentar |
| `TRANSICION_INVALIDA` | `INTERNAL` | `TRANSICION_INVALIDA` | El dominio recibió un cambio de estado que no permite; indica un defecto o datos corruptos |
| Token ausente o inválido | `UNAUTHENTICATED` | `TOKEN_INVALIDO` | Falta `authorization`, no usa el esquema `Bearer` o el JWT no se puede validar |
| Rol sin permiso | `PERMISSION_DENIED` | `PERMISO_DENEGADO` | El token es válido pero su rol no puede ejecutar la operación, o el método no está en la matriz de permisos |
| Error no previsto | `INTERNAL` | `ERROR_INTERNO` | Cualquier fallo no clasificado; el mensaje no expone detalles internos |

Una reserva u orden que pertenece a otro comprador se responde como `NO_ENCONTRADO`, para no revelar su existencia.

`TOKEN_INVALIDO`, `PERMISO_DENEGADO` y `ERROR_INTERNO` ya están implementados. Los dos primeros se responden antes de llegar al servicio, y la autenticación se comprueba primero; `ERROR_INTERNO` lo responde `CatalogoService` ante una falla no prevista y cada servicio nuevo debe hacer lo mismo con `ErroresGrpc.errorInterno()`. Los demás errores son el contrato que deben cumplir los servicios. La matriz de permisos está descrita en la sección de seguridad de [`../README.md`](../README.md).
