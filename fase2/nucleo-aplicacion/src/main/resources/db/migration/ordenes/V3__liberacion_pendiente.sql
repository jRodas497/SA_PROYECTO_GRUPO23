-- Liberación del asiento de una orden rechazada: la orden se guarda RECHAZADA y, en la misma sentencia, queda marcada
-- con la liberación pendiente. Después de liberar, el orquestador apaga la bandera. Si Inventario no responde, la
-- recuperación la reintenta; así el rechazo nunca depende de que Inventario esté disponible.

ALTER TABLE ordenes.ordenes ADD COLUMN liberacion_pendiente boolean NOT NULL DEFAULT false;

-- Solo una orden rechazada puede tener un asiento por liberar. Las filas que ya existían quedan con false: antes de
-- este cambio el asiento se liberaba antes de guardar el rechazo.
ALTER TABLE ordenes.ordenes ADD CONSTRAINT liberacion_pendiente_solo_rechazada
    CHECK (NOT liberacion_pendiente OR estado = 'RECHAZADA');

-- Lo que busca la recuperación: órdenes rechazadas con el asiento todavía sin liberar.
CREATE INDEX ordenes_liberacion_pendiente ON ordenes.ordenes (actualizada_en) WHERE liberacion_pendiente;
