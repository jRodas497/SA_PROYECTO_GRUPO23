# Núcleo de Aplicación: Inventario, Órdenes y Pagos

Código del bloque de Aplicación (Integrante 2) que **no depende del esqueleto del monolito**: dominio, casos de uso, puertos y adaptadores de persistencia, con sus pruebas. Hoy contiene el módulo **Inventario** (T09, T10 y T11).

Se escribió como proyecto Maven aparte antes de que existiera el esqueleto (T01). Ya sigue sus convenciones (paquetes `dominio`, `aplicacion` y `adaptador`; migraciones en `db/migration/inventario`; el esquema lo crea la infraestructura), así que pasa a `fase1/nucleo-aplicacion` como módulo Maven sin cambios de código.

## Cómo correr las pruebas

```bash
cd nucleo-aplicacion
mvn test
```

- Requiere Java 21 o superior y Maven.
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
| Esqueleto, `DataSource`, Flyway y tareas programadas | Integrante 1 (T01) | crear `JdbcClient`, `TransaccionesJdbc` y los casos de uso como beans; programar `ExpirarReservas.ejecutar()` cada pocos segundos |
| `.proto` | Integrante 1 (T02) | adaptador gRPC que llama a `ReservarAsiento` y `ConsultarDisponibilidad` y traduce `ErrorInventario.Motivo` a códigos gRPC |
| `compradorId` desde el JWT | Integrante 1 (T04) | el adaptador gRPC lo pasa a `ReservarAsiento.Solicitud` |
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
