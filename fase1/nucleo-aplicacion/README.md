# Núcleo de Aplicación: Inventario, Órdenes y Pagos

Módulo Maven del bloque de Aplicación (Integrante 2): dominio, casos de uso, puertos y adaptadores de persistencia, con sus pruebas. Hoy contiene el módulo **Inventario** (T09, T10 y T11).

Sigue las convenciones del esqueleto: paquetes `dominio`, `aplicacion` y `adaptador` por módulo; migraciones en `src/main/resources/db/migration/inventario/`; el esquema lo crea la infraestructura. El monolito depende de este módulo, así que al arrancar aplica la migración de `inventario` y las reglas de ArchUnit revisan sus clases.

## Cómo correr las pruebas

Desde `fase1/`:

```bash
./mvnw verify                         # todo: monolito, Catálogo y Aplicación, con las reglas de arquitectura
./mvnw -pl nucleo-aplicacion test     # solo este módulo
```

- Requiere JDK 21; el wrapper descarga Maven.
- Las pruebas de `adaptador/persistencia` levantan un PostgreSQL 18.7 (la misma imagen que la infraestructura) con Testcontainers, así que necesitan Docker. Sin Docker se omiten y el resto corre igual.
- `ConcurrenciaReservaTest` imprime el resultado de la ráfaga, por ejemplo: `200 solicitudes simultaneas por evento-…/A-1-1 en 110 ms: {ASIENTO_NO_DISPONIBLE=199, OK=1}`.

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
```

Migración: `src/main/resources/db/migration/inventario/V1__esquema_inventario.sql` (tablas `asientos_evento`, `reservas` y `outbox`). El esquema `inventario` lo crea la infraestructura, igual que en el monolito.

## Reglas que garantiza

| Regla | Dónde se hace cumplir |
|---|---|
| Un asiento de un evento se reserva una sola vez | `UPDATE ... WHERE estado = 'DISPONIBLE'` y el índice único parcial `una_reserva_viva_por_asiento` |
| Un reintento del mismo `requestId` no crea otra reserva | búsqueda previa y `UNIQUE (comprador_id, request_id)` |
| Solo se confirma una reserva vigente | `UPDATE reservas ... WHERE estado = 'ACTIVA' AND expires_at > :ahora` |
| Una expiración atrasada no libera la reserva de otro comprador | liberación condicionada a `reserva_id = :reservaId` |
| El cambio de estado y su evento se guardan juntos | la Outbox se escribe en la misma transacción |
| El asiento apunta a una reserva si y solo si no está DISPONIBLE | `CHECK asiento_estado_coherente` |

## Puntos de integración con el resto del equipo

| Lo que falta | De quién | Cómo se conecta |
|---|---|---|
| Beans en la raíz de composición | Integrante 2 (C3), sobre el esqueleto de T01 | crear `JdbcClient`, `TransaccionesJdbc` y los casos de uso como beans en `RaizDeComposicion`; programar `ExpirarReservas.ejecutar()` cada pocos segundos. La migración ya se aplica al arrancar |
| Adaptador gRPC de `InventarioService` | Integrante 2 (C3), sobre el `.proto` de T02 | llamar a `ReservarAsiento` y `ConsultarDisponibilidad` y traducir `ErrorInventario.Motivo` con la tabla de errores de `proto/README.md` (los nombres de motivo ya coinciden con los `reason`) |
| `compradorId` desde el JWT | Integrante 1 (T04, ya en `develop`) | el adaptador gRPC toma `ContextoDeSeguridad.principalActual()` (el `sub` del token) y lo pasa a `ReservarAsiento.Solicitud`; la matriz de permisos ya cubre `ReservarAsiento` y `ObtenerDisponibilidad` |
| Semilla del estadio | Integrante 1 (T03/T05) | llamar a `InicializarAsientos.ejecutar(eventoId, asientos)`; es idempotente |
| Disponibilidad en Catálogo | Integrante 1 (T05) | llamar a `ConsultarDisponibilidad.disponiblesPorZona(eventoId)` |
| Relay de la Outbox | Integrante 1 (T06) | leer `inventario.outbox WHERE publicado_en IS NULL`; el `id` es el `eventId` y `clave` es la clave Kafka |
| Esquemas Avro | Integrante 3 (T17) | campos del payload; los tópicos `reserva-creada` y `reserva-expirada` ya son los de `fase1/infra/kafka/topicos.txt` |
| Correlation ID | Integrante 3 (T20) | el `Supplier<String>` del constructor de `OutboxJdbc` |

## Consultas útiles para diagnóstico

```sql
-- Estado de un asiento y de sus reservas
SELECT estado, reserva_id FROM inventario.asientos_evento WHERE evento_id = :e AND asiento_id = :a;
SELECT estado, count(*) FROM inventario.reservas WHERE evento_id = :e AND asiento_id = :a GROUP BY estado;

-- Reservas vencidas que la tarea de expiración todavía no procesó (debería ser 0 o casi 0)
SELECT count(*) FROM inventario.reservas WHERE estado = 'ACTIVA' AND expires_at <= now();

-- Eventos pendientes de publicar (sube si Kafka está caído)
SELECT tipo_evento, count(*) FROM inventario.outbox WHERE publicado_en IS NULL GROUP BY 1;
```
