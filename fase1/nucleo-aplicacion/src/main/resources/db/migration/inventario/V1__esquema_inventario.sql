-- Esquema del módulo Inventario: disponibilidad de cada asiento en cada evento y sus reservas.
-- Ningún otro módulo lee ni escribe estas tablas; lo hacen por los puertos de Inventario.
-- El esquema lo crea la infraestructura (infra/postgres/init/01-esquemas.sql), no esta migración.

-- Copia de los datos del asiento (Catálogo es el dueño) para responder la disponibilidad sin leer Catálogo.
CREATE TABLE inventario.asientos_evento (
    evento_id  text   NOT NULL,
    asiento_id text   NOT NULL,
    zona_id    text   NOT NULL,
    seccion    text   NOT NULL,
    fila       text   NOT NULL,
    numero     int    NOT NULL CHECK (numero > 0),
    estado     text   NOT NULL DEFAULT 'DISPONIBLE' CHECK (estado IN ('DISPONIBLE', 'RESERVADO', 'VENDIDO')),
    reserva_id uuid,
    version    bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (evento_id, asiento_id),
    -- Invariante: el asiento apunta a una reserva si y solo si no está DISPONIBLE.
    CONSTRAINT asiento_estado_coherente CHECK ((estado = 'DISPONIBLE') = (reserva_id IS NULL))
);

CREATE INDEX asientos_evento_por_zona ON inventario.asientos_evento (evento_id, zona_id, estado);

CREATE TABLE inventario.reservas (
    reserva_id     uuid        PRIMARY KEY,
    comprador_id   text        NOT NULL,
    request_id     text        NOT NULL,
    evento_id      text        NOT NULL,
    asiento_id     text        NOT NULL,
    zona_id        text        NOT NULL,
    estado         text        NOT NULL CHECK (estado IN ('ACTIVA', 'CONFIRMADA', 'LIBERADA', 'EXPIRADA')),
    creada_en      timestamptz NOT NULL,
    expires_at     timestamptz NOT NULL,
    orden_id       uuid,
    actualizada_en timestamptz NOT NULL,
    -- Un reintento del mismo request del comprador no crea otra reserva.
    CONSTRAINT reserva_por_solicitud UNIQUE (comprador_id, request_id),
    CONSTRAINT reserva_de_asiento FOREIGN KEY (evento_id, asiento_id) REFERENCES inventario.asientos_evento,
    CONSTRAINT reserva_vence_despues CHECK (expires_at > creada_en),
    CONSTRAINT confirmada_con_orden CHECK ((estado = 'CONFIRMADA') = (orden_id IS NOT NULL))
);

-- Segunda barrera contra la sobreventa: como máximo una reserva viva por asiento y evento.
CREATE UNIQUE INDEX una_reserva_viva_por_asiento
    ON inventario.reservas (evento_id, asiento_id) WHERE estado IN ('ACTIVA', 'CONFIRMADA');

-- Lo que busca la tarea de expiración.
CREATE INDEX reservas_activas_por_vencimiento ON inventario.reservas (expires_at) WHERE estado = 'ACTIVA';

-- El asiento se marca antes de insertar la reserva, en la misma transacción: la llave se revisa al hacer commit.
ALTER TABLE inventario.asientos_evento
    ADD CONSTRAINT asiento_apunta_a_reserva FOREIGN KEY (reserva_id) REFERENCES inventario.reservas
    DEFERRABLE INITIALLY DEFERRED;

-- Outbox transaccional: el evento se guarda en la misma transacción que el cambio de estado.
-- El relay de Plataforma (T06) publica en Kafka y llena publicado_en solo cuando el broker confirma.
CREATE TABLE inventario.outbox (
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

CREATE INDEX outbox_pendientes ON inventario.outbox (creado_en) WHERE publicado_en IS NULL;
