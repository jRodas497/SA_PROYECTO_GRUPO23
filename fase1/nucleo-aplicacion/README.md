# Núcleo de Aplicación: Inventario, Órdenes y Pagos

Módulo Maven del bloque de Aplicación (Integrante 2): dominio, casos de uso, puertos y adaptadores de persistencia, con sus pruebas. Contiene **Inventario** (T09, T10 y T11), **Órdenes** (T12) con la **Saga orquestada** de la compra (T14), y **Pagos** (T13), una pasarela simulada.

Sigue las convenciones del esqueleto: paquetes `dominio`, `aplicacion` y `adaptador` por módulo; migraciones en `src/main/resources/db/migration/<modulo>/`; los esquemas los crea la infraestructura. El monolito depende de este módulo, así que al arrancar aplica las migraciones de `inventario`, `ordenes` y `pagos`, y las reglas de ArchUnit revisan sus clases. Los adaptadores gRPC y la configuración de Spring de cada módulo están en el monolito (`ticketera.<modulo>.adaptador.grpc` y `ticketera.plataforma.configuracion`).

## Cómo correr las pruebas

Desde `fase1/`:

```bash
./mvnw verify                         # todo: monolito, Catálogo y Aplicación, con las reglas de arquitectura
./mvnw -pl nucleo-aplicacion test     # solo este módulo
```

- Requiere JDK 21; el wrapper descarga Maven.
- Las pruebas de `adaptador/persistencia` levantan un PostgreSQL 18.7 (la misma imagen que la infraestructura) con Testcontainers, así que necesitan Docker. Sin Docker se omiten y el resto corre igual.
- `ConcurrenciaReservaTest` imprime el resultado de la ráfaga, por ejemplo: `200 solicitudes simultaneas por evento-…/A-1-1 en 110 ms: {ASIENTO_NO_DISPONIBLE=199, OK=1}`.
- `pruebas/saga/reinicio_a_mitad.py 20` necesita la pila de Compose arriba, con asientos sembrados. Corta el monolito con `SIGKILL` a mitad de una ráfaga de compras, lo vuelve a levantar y verifica que cada orden termina una sola vez ([evidencia](../docs/evidencias/saga/LEEME.md)).

## Estructura (arquitectura hexagonal)

```
ticketera/inventario/
├── dominio/                    Java puro: sin Spring, sin JDBC
│   ├── AsientoEvento           asiento de un evento: DISPONIBLE → RESERVADO → VENDIDO
│   ├── Reserva                 ACTIVA → CONFIRMADA | LIBERADA | EXPIRADA, vence a los 10 minutos
│   ├── ReservaCreada, ReservaExpirada   eventos de dominio
│   └── ErrorInventario         errores de negocio con su motivo
├── aplicacion/                 casos de uso; dependen solo del dominio y de los puertos
│   ├── ReservarAsiento         RPC ReservarAsiento
│   ├── ConsultarDisponibilidad RPC ObtenerDisponibilidad y puerto disponiblesPorZona (Catálogo)
│   ├── InicializarAsientos     puerto para la semilla del estadio
│   ├── GestionReservas         puertos del orquestador: obtenerVigente, confirmar, liberar
│   ├── ExpirarReservas         tarea periódica de expiración
│   └── puertos/                interfaces que implementan los adaptadores
└── adaptador/persistencia/    PostgreSQL con JdbcClient y transacciones de Spring

ticketera/ordenes/
├── dominio/
│   ├── Orden                   PENDIENTE_PAGO al crearse; tiene boleto solo si está COMPLETADA
│   ├── EstadoOrden             estados de la orden, que también son los pasos de la Saga, y sus transiciones
│   ├── Dinero                  monto en centavos y moneda
│   ├── OrdenCreada             evento de dominio: la solicitud de pago
│   └── ErrorOrdenes            errores de negocio con los mismos motivos que la tabla de proto/README.md
├── aplicacion/
│   ├── CrearOrden              RPC CrearOrden: una orden por reserva, con el precio de Catálogo
│   ├── ConsultarOrden          RPC ConsultarOrden: solo las órdenes del comprador, con el QR si está COMPLETADA
│   ├── OrquestadorDeCompra     la Saga: pide cobro, venta del asiento y boleto, y compensa
│   └── puertos/                ReservasDeInventario, CobrosDePagos, BoletosDeNotificaciones, PreciosDeCatalogo,
│                               RepositorioOrdenes, PublicadorEventos, Transacciones
└── adaptador/
    ├── persistencia/           PostgreSQL con JdbcClient; OrdenCreada en ordenes.outbox, pasos en ordenes.saga_pasos
    ├── inventario/             ReservasEnInventario: obtenerVigente, confirmar y liberar sobre GestionReservas
    └── pagos/                  CobrosEnPagos: CobrarOrden y RevertirPago, en el mismo proceso

ticketera/pagos/
├── dominio/
│   ├── Pago                    APROBADO, RECHAZADO o PENDIENTE al cobrarse; REVERTIDO si la Saga lo compensa
│   ├── ModoDeCobro             cómo responde la pasarela simulada: APROBAR, RECHAZAR, RECHAZAR_FONDOS, APROBAR_TARDE
│   ├── MotivoRechazo           TARJETA_RECHAZADA o FONDOS_INSUFICIENTES
│   ├── PagoAprobado, PagoRechazado   eventos de dominio
│   └── ErrorPagos              errores de negocio con su motivo
├── aplicacion/
│   ├── CobrarOrden             un pago por orden; el resultado depende del modo
│   ├── AprobarPagosTardios     tarea periódica que aprueba los pagos PENDIENTE cuya hora ya llegó
│   ├── RevertirPago            puerto del orquestador para compensar un pago aprobado
│   └── puertos/                RepositorioPagos, PublicadorEventos, Transacciones
└── adaptador/persistencia/    PostgreSQL con JdbcClient; PagoAprobado y PagoRechazado en pagos.outbox
```

Algunas piezas de Órdenes están en el monolito, porque es el único módulo Maven que ve los otros módulos o tiene Kafka:

- `PreciosEnCatalogo`: el precio de la zona, desde Catálogo.
- `BoletosEnNotificaciones`: `EmitirBoleto` y `ConsultarBoleto` de Notificaciones.
- `ConsumidorDeLaSaga` y `EventosDeLaSaga` (`adaptador/kafka`): escuchan `pago-aprobado`, `pago-rechazado` y `reserva-expirada`.
- `TareasDeLaSaga` (`adaptador/programacion`): piden los cobros nuevos y retoman las órdenes detenidas.

## La Saga de compra

El orquestador vive en Órdenes y da cada orden por un puerto en el mismo proceso. Las respuestas que pueden tardar, el resultado del cobro y el vencimiento de la reserva, llegan como eventos de Kafka. Por qué se decidió así, las alternativas descartadas y la evidencia están en el [ADR-003](../docs/adr/ADR-003-saga-orquestada.md).

```
CrearOrden ─▶ PENDIENTE_PAGO ──(tarea, cada 1 s)──▶ Pagos.cobrar
pago-aprobado ─▶ PAGO_APROBADO ─▶ CONFIRMANDO_ASIENTO ─▶ Inventario.confirmar
                    CONFIRMADA ─▶ PENDIENTE_BOLETO ─▶ Notificaciones.emitir ─▶ COMPLETADA
                    NO_VIGENTE ─▶ COMPENSANDO ─▶ Pagos.revertir + Inventario.liberar ─▶ COMPENSADA
pago-rechazado ─▶ Inventario.liberar ─▶ RECHAZADA
reserva-expirada (orden en PENDIENTE_PAGO) ─▶ EXPIRADA ──pago tardío──▶ COMPENSANDO ─▶ COMPENSADA
```

- Cada paso se guarda en `ordenes.ordenes.estado` antes de llamar al módulo siguiente, con `UPDATE ... WHERE estado = :desde`. En la misma sentencia queda un renglón en `ordenes.saga_pasos` con el motivo y la correlación.
- El boleto se pide solo cuando Inventario respondió `CONFIRMADA`.
- Las llamadas a otros módulos son idempotentes. Si una falla, la excepción sube: el consumidor no confirma el offset y Kafka entrega el evento otra vez. Si el monolito se reinicia a la mitad, `retomarDetenidas` sigue desde el paso guardado.
- El consumidor (grupo `ordenes-saga`) confirma el offset a mano después de atender cada evento, deduplica por `eventId` con Redis y abre la correlación del header. La orden guarda la correlación de `CrearOrden`, y las tareas la reabren, así que un solo `x-correlation-id` sigue la compra hasta el boleto.

| Propiedad | Por defecto | Qué controla |
|---|---|---|
| `ticketera.ordenes.saga.intervalo-cobros` | `PT1S` | cada cuánto se piden los cobros nuevos |
| `ticketera.ordenes.saga.intervalo-recuperacion` | `PT15S` | cada cuánto se buscan órdenes detenidas |
| `ticketera.ordenes.saga.detenida-tras` | `PT30S` | cuánto tiempo sin cambios hace falta para retomar una orden |

Migraciones:

- `db/migration/inventario/V1__esquema_inventario.sql`: tablas `asientos_evento`, `reservas` y `outbox`.
- `db/migration/ordenes/V1__esquema_ordenes.sql`: tablas `ordenes` y `outbox`.
- `db/migration/ordenes/V2__pasos_de_la_saga.sql`: columnas `cobro_solicitado_en` y `correlation_id`, índices de las tareas y tabla `saga_pasos`.
- `db/migration/pagos/V1__esquema_pagos.sql`: tablas `pagos` y `outbox`.

Los esquemas los crea la infraestructura, igual que en el monolito.

## Reglas que garantiza

| Regla | Dónde se hace cumplir |
|---|---|
| Un asiento de un evento se reserva una sola vez | `UPDATE ... WHERE estado = 'DISPONIBLE'` y el índice único parcial `una_reserva_viva_por_asiento` |
| Un reintento del mismo `requestId` no crea otra reserva | búsqueda previa y `UNIQUE (comprador_id, request_id)` |
| Solo se confirma una reserva vigente | `UPDATE reservas ... WHERE estado = 'ACTIVA' AND expires_at > :ahora` |
| Una expiración atrasada no libera la reserva de otro comprador | liberación condicionada a `reserva_id = :reservaId` |
| El cambio de estado y su evento se guardan juntos | la Outbox se escribe en la misma transacción |
| El asiento apunta a una reserva si y solo si no está DISPONIBLE | `CHECK asiento_estado_coherente` |
| Una reserva tiene una sola orden, aunque `CrearOrden` se repita o compita | `UNIQUE (reserva_id)` con `INSERT ... ON CONFLICT DO NOTHING`; el perdedor lee la orden ganadora |
| El total no lo envía el cliente | `CrearOrden` lo toma de Catálogo por la zona de la reserva |
| Una reserva u orden de otro comprador no se revela | `CrearOrden` y `ConsultarOrden` responden `NO_ENCONTRADO` |
| Solo una orden COMPLETADA tiene boleto | `CHECK completada_con_boleto` y el constructor de `Orden` |
| Un paso de la Saga se da una sola vez, aunque dos procesos lo intenten | `UPDATE ordenes ... WHERE estado = :desde`; el perdedor relee la orden. La prueba con 20 hilos deja 1 paso |
| No hay boleto sin asiento vendido | el orquestador pide el boleto solo después de `confirmar` = `CONFIRMADA`; `EstadoOrden` no permite pasar de `PAGO_APROBADO` a `PENDIENTE_BOLETO` |
| Un pago que llega tarde se devuelve | `EXPIRADA → COMPENSANDO → COMPENSADA` con `RevertirPago` |
| Una orden se cobra una sola vez, aunque `OrdenCreada` llegue repetida | `UNIQUE (orden_id)` con `INSERT ... ON CONFLICT DO NOTHING`; el repetido no vuelve a emitir eventos |
| Un pago rechazado siempre dice por qué | `CHECK rechazado_con_motivo` y el constructor de `Pago` |
| Un pago tardío se aprueba una sola vez | `UPDATE pagos ... WHERE estado = 'PENDIENTE'` y `PagoAprobado` en la misma transacción |
| Solo se revierte un pago aprobado, y una vez | `UPDATE pagos ... WHERE estado = 'APROBADO'`; repetir la compensación responde otra vez `REVERTIDO` sin cambiar nada, y si no hubo pago aprobado responde `SIN_PAGO_APROBADO` |

## Puntos de integración con el resto del equipo

| Qué | Estado | Cómo se conecta |
|---|---|---|
| Servicios gRPC | listos | `ServicioDeInventario` y `ServicioDeOrdenes` en el monolito; el `compradorId` es el `sub` de `ContextoDeSeguridad.principalActual()` |
| Beans | listos | `ConfiguracionDeInventario`, `ConfiguracionDeOrdenes` y `ConfiguracionDePagos`, aparte de `RaizDeComposicion` |
| Expiración de reservas | lista | `TareaDeExpiracion` cada 15 s |
| Pagos tardíos | lista | `TareaDePagosTardios` cada 5 s (`ticketera.pagos.intervalo-tardios`) |
| Saga | lista (T14) | `OrquestadorDeCompra` con `ConsumidorDeLaSaga` y `TareasDeLaSaga`; emite el boleto con `EmitirBoleto` de Notificaciones y lo devuelve con su QR en `ConsultarOrden` |
| Modo de la pasarela | listo | `TICKETERA_PAGOS_MODO` en Compose; ver abajo |
| Publicación de las Outbox | lista (Plataforma) | el publicador único encuentra `inventario.outbox`, `ordenes.outbox` y `pagos.outbox` por `information_schema` |
| Semilla del estadio | lista (Plataforma) | `SemillaDeInventario` llama a `InicializarAsientos.ejecutar(eventoId, asientos)` en cada arranque con los asientos de Catálogo; es idempotente. Respaldo manual: `pruebas/sembrar_asientos.sh` |

### Modos de la pasarela simulada

| `TICKETERA_PAGOS_MODO` | Resultado del cobro | Evento |
|---|---|---|
| `APROBAR` (por defecto) | `APROBADO` | `PagoAprobado` en el momento |
| `RECHAZAR` | `RECHAZADO` con `TARJETA_RECHAZADA` | `PagoRechazado` |
| `RECHAZAR_FONDOS` | `RECHAZADO` con `FONDOS_INSUFICIENTES` | `PagoRechazado` |
| `APROBAR_TARDE` | `PENDIENTE` hasta `ticketera.pagos.retraso-tardio` (10 min 30 s) | `PagoAprobado` cuando la tarea lo aprueba |

`APROBAR_TARDE` sirve para el caso de pago tardío: la aprobación llega después de que la reserva venció a los 10 minutos, y la Saga tiene que compensar. El modo se lee al arrancar y queda en el registro (`Pasarela de pagos simulada`, con `modo` y `retrasoTardio`), así que cambiarlo requiere reiniciar el monolito:

```bash
TICKETERA_PAGOS_MODO=APROBAR_TARDE docker compose up -d monolito
```

## Consultas útiles para diagnóstico

```sql
-- Estado de un asiento y de sus reservas
SELECT estado, reserva_id FROM inventario.asientos_evento WHERE evento_id = :e AND asiento_id = :a;
SELECT estado, count(*) FROM inventario.reservas WHERE evento_id = :e AND asiento_id = :a GROUP BY estado;

-- Reservas vencidas que la tarea de expiración todavía no procesó (debería ser 0 o casi 0)
SELECT count(*) FROM inventario.reservas WHERE estado = 'ACTIVA' AND expires_at <= now();

-- Eventos pendientes de publicar (sube si Kafka está caído)
SELECT tipo_evento, count(*) FROM inventario.outbox WHERE publicado_en IS NULL GROUP BY 1;

-- La orden de una reserva y si su OrdenCreada ya se publicó
SELECT orden_id, estado, total_centavos, moneda FROM ordenes.ordenes WHERE reserva_id = :r;
SELECT tipo_evento, publicado_en IS NOT NULL AS publicado, intentos FROM ordenes.outbox WHERE clave = :r;

-- El pago de una orden y sus eventos
SELECT estado, motivo, aprobar_en FROM pagos.pagos WHERE orden_id = :o;
SELECT tipo_evento, publicado_en IS NOT NULL AS publicado FROM pagos.outbox WHERE payload->>'ordenId' = :o;

-- Por qué una orden terminó como terminó: sus pasos, con motivo y correlación
SELECT desde, hacia, motivo, ocurrido_en, correlation_id FROM ordenes.saga_pasos WHERE orden_id = :o ORDER BY id;

-- Órdenes detenidas en un paso intermedio (la recuperación las retoma a los 30 s)
SELECT orden_id, estado, actualizada_en FROM ordenes.ordenes
 WHERE estado IN ('PAGO_APROBADO', 'CONFIRMANDO_ASIENTO', 'PENDIENTE_BOLETO', 'COMPENSANDO');

-- Pagos tardíos que la tarea todavía no aprobó aunque ya les tocaba (debería ser 0 o casi 0)
SELECT count(*) FROM pagos.pagos WHERE estado = 'PENDIENTE' AND aprobar_en <= now();
```
