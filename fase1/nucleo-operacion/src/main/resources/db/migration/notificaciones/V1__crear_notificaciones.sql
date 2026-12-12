-- Esquema del módulo Notificaciones: los boletos emitidos y su Outbox.
-- Ningún otro módulo lee ni escribe estas tablas; lo hacen por los puertos de Notificaciones.
-- El esquema lo crea la infraestructura (infra/postgres/init/01-esquemas.sql), no esta migración.

CREATE TABLE notificaciones.boletos (
    boleto_id    uuid        PRIMARY KEY,
    orden_id     uuid        NOT NULL,
    reserva_id   uuid        NOT NULL,
    evento_id    text        NOT NULL,
    asiento_id   text        NOT NULL,
    comprador_id text        NOT NULL,
    codigo_qr    text        NOT NULL,
    imagen_qr    text        NOT NULL,              -- SVG del código QR
    emitido_en   timestamptz NOT NULL,
    -- Una sola emisión por unidad vendida, aunque Redis esté vacío o dos consumidores compitan.
    CONSTRAINT boleto_por_orden UNIQUE (orden_id),
    CONSTRAINT boleto_por_reserva UNIQUE (reserva_id),
    CONSTRAINT boleto_por_asiento UNIQUE (evento_id, asiento_id),
    CONSTRAINT boleto_con_qr_unico UNIQUE (codigo_qr)
);

-- Outbox transaccional, con las mismas columnas que las demás para que un solo relay las publique.
CREATE TABLE notificaciones.outbox (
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

CREATE INDEX outbox_pendientes ON notificaciones.outbox (creado_en) WHERE publicado_en IS NULL;
