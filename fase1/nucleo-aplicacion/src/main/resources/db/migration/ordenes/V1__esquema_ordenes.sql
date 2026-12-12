-- Esquema del módulo Órdenes: cada orden de compra, que también es el estado de su Saga orquestada.
-- Ningún otro módulo lee ni escribe estas tablas; lo hacen por los casos de uso de Órdenes.
-- El esquema lo crea la infraestructura (infra/postgres/init/01-esquemas.sql), no esta migración.

CREATE TABLE ordenes.ordenes (
    orden_id           uuid        PRIMARY KEY,
    reserva_id         uuid        NOT NULL,
    comprador_id       text        NOT NULL,
    clave_idempotencia text        NOT NULL,
    evento_id          text        NOT NULL,
    asiento_id         text        NOT NULL,
    moneda             text        NOT NULL,
    total_centavos     bigint      NOT NULL CHECK (total_centavos >= 0),
    estado             text        NOT NULL CHECK (estado IN ('PENDIENTE_PAGO', 'PAGO_APROBADO',
                                       'CONFIRMANDO_ASIENTO', 'PENDIENTE_BOLETO', 'COMPLETADA', 'COMPENSANDO',
                                       'RECHAZADA', 'EXPIRADA', 'COMPENSADA')),
    reserva_expira_en  timestamptz NOT NULL,          -- para reconocer un pago que llega después de vencer
    creada_en          timestamptz NOT NULL,
    actualizada_en     timestamptz NOT NULL,
    boleto_id          text,
    -- CrearOrden consume la reserva: un reintento, con la misma clave o con otra, devuelve la misma orden.
    CONSTRAINT una_orden_por_reserva UNIQUE (reserva_id),
    CONSTRAINT completada_con_boleto CHECK ((estado = 'COMPLETADA') = (boleto_id IS NOT NULL))
);

-- Outbox transaccional: el evento se guarda en la misma transacción que la orden.
-- Mismas columnas que las demás Outbox; el publicador de Plataforma la encuentra por information_schema.
CREATE TABLE ordenes.outbox (
    id             uuid        PRIMARY KEY,           -- es el eventId; los reintentos del publicador lo reutilizan
    tipo_evento    text        NOT NULL,
    topico         text        NOT NULL,
    clave          text        NOT NULL,              -- clave Kafka: reservaId
    payload        jsonb       NOT NULL,              -- registro lógico; el publicador lo serializa a Avro
    correlation_id text,                              -- va al header x-correlation-id
    creado_en      timestamptz NOT NULL DEFAULT now(),
    publicado_en   timestamptz,
    intentos       int         NOT NULL DEFAULT 0,
    ultimo_error   text
);

CREATE INDEX outbox_pendientes ON ordenes.outbox (creado_en) WHERE publicado_en IS NULL;
