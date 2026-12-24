-- Contexto de traza (W3C traceparent) de la llamada que dejó cada evento en la Outbox. El publicador lo necesita para que
-- el envío a Kafka, que ocurre después y tal vez en otra réplica, quede en la misma traza que la operación que lo originó.
--
-- Va en su propia tabla, sin llave foránea, para no cambiar notificaciones.outbox: el corte copia esa tabla con pg_dump y las
-- columnas tienen que ser las mismas en los dos lados. Un evento sin fila aquí se publica igual, sin traza de origen.
CREATE TABLE notificaciones.outbox_trazas (
    evento_id   uuid PRIMARY KEY,   -- notificaciones.outbox.id; la fila se borra al publicar el evento
    traceparent text NOT NULL
);
