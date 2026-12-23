-- Contexto de traza (W3C traceparent) de la llamada que dejó cada evento en la Outbox. El relay lo necesita para que el
-- envío a Kafka, que ocurre después y tal vez en otra réplica, quede en la misma traza que el cobro.
--
-- Va en su propia tabla, sin llave foránea, para no cambiar pagos.outbox: el corte y su vuelta atrás (corte/) copian esa
-- tabla con pg_dump desde el monolito y hacia él, y las columnas tienen que ser las mismas en los dos lados.
CREATE TABLE pagos.outbox_trazas (
    evento_id   uuid PRIMARY KEY,   -- pagos.outbox.id; la fila se borra al publicar el evento
    traceparent text NOT NULL
);
