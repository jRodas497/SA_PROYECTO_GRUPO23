-- Esquema de la base propia de Pagos. Las tablas son las mismas de V1__esquema_pagos.sql de la Fase 1
-- (nucleo-aplicacion/src/main/resources/db/migration/pagos), con las mismas columnas y restricciones:
-- así la migración de datos (T11) copia las filas sin transformarlas y conserva los ids.
-- La diferencia es que aquí el esquema lo crea la migración, porque la base ya no es la del monolito.

CREATE SCHEMA IF NOT EXISTS pagos;

CREATE TABLE pagos.pagos (
    pago_id        uuid        PRIMARY KEY,
    orden_id       uuid        NOT NULL,
    reserva_id     uuid        NOT NULL,
    monto_centavos bigint      NOT NULL CHECK (monto_centavos >= 0),
    moneda         text        NOT NULL,
    estado         text        NOT NULL CHECK (estado IN ('PENDIENTE', 'APROBADO', 'RECHAZADO', 'REVERTIDO')),
    motivo         text        CHECK (motivo IN ('TARJETA_RECHAZADA', 'FONDOS_INSUFICIENTES')),
    aprobar_en     timestamptz,                       -- solo para el modo APROBAR_TARDE
    creado_en      timestamptz NOT NULL,
    actualizado_en timestamptz NOT NULL,
    -- Un pago por orden: es la clave idempotente del cobro, aunque CobrarOrden llegue varias veces.
    CONSTRAINT un_pago_por_orden UNIQUE (orden_id),
    CONSTRAINT rechazado_con_motivo CHECK ((estado = 'RECHAZADO') = (motivo IS NOT NULL))
);

-- Lo que busca la tarea que aprueba los pagos tardíos.
CREATE INDEX pagos_pendientes_por_hora ON pagos.pagos (aprobar_en) WHERE estado = 'PENDIENTE';

-- Outbox transaccional: el evento se guarda en la misma transacción que el pago.
CREATE TABLE pagos.outbox (
    id             uuid        PRIMARY KEY,           -- es el eventId; los reintentos del relay lo reutilizan
    tipo_evento    text        NOT NULL,
    topico         text        NOT NULL,
    clave          text        NOT NULL,              -- clave Kafka: reservaId
    payload        jsonb       NOT NULL,              -- registro lógico; el relay lo serializa a Avro
    correlation_id text,                              -- va al header x-correlation-id
    creado_en      timestamptz NOT NULL DEFAULT now(),
    publicado_en   timestamptz,
    intentos       int         NOT NULL DEFAULT 0,
    ultimo_error   text
);

CREATE INDEX outbox_pendientes ON pagos.outbox (creado_en) WHERE publicado_en IS NULL;
