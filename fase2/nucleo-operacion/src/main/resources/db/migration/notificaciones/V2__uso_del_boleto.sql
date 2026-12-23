-- Uso del boleto en la entrada del evento. Las tres columnas se llenan juntas y una sola vez, con un UPDATE condicionado
-- a que usado_en siga vacío. Son opcionales para que la versión anterior del servicio siga insertando durante el despliegue.
ALTER TABLE notificaciones.boletos
    ADD COLUMN usado_en   timestamptz,
    ADD COLUMN usado_por  text,                       -- sub de quien escaneó; nunca su nombre ni su correo
    ADD COLUMN escaneo_id uuid,                       -- lectura que lo usó; reconoce el reintento de la misma lectura
    ADD CONSTRAINT boleto_uso_completo CHECK (
        (usado_en IS NULL AND usado_por IS NULL AND escaneo_id IS NULL)
        OR (usado_en IS NOT NULL AND usado_por IS NOT NULL AND escaneo_id IS NOT NULL));
