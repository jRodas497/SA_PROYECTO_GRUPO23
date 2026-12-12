-- Saga orquestada (T14): cuándo se pidió el cobro de cada orden y el historial de pasos.
-- El estado de la Saga sigue siendo la columna estado de ordenes.ordenes; esta migración solo agrega lo que necesitan
-- la tarea que pide los cobros, la recuperación después de una caída y el diagnóstico.

ALTER TABLE ordenes.ordenes ADD COLUMN cobro_solicitado_en timestamptz;

-- El id de correlación de la petición CrearOrden. Las tareas lo reabren al pedir el cobro o retomar la Saga, así un
-- solo x-correlation-id sigue la compra hasta el boleto.
ALTER TABLE ordenes.ordenes ADD COLUMN correlation_id text;

-- Lo que busca la tarea de cobros: órdenes nuevas cuyo cobro todavía no se pidió.
CREATE INDEX ordenes_sin_cobro ON ordenes.ordenes (creada_en)
    WHERE estado = 'PENDIENTE_PAGO' AND cobro_solicitado_en IS NULL;

-- Lo que busca la recuperación: órdenes en un paso intermedio de la Saga.
CREATE INDEX ordenes_en_proceso ON ordenes.ordenes (actualizada_en)
    WHERE estado IN ('PAGO_APROBADO', 'CONFIRMANDO_ASIENTO', 'PENDIENTE_BOLETO', 'COMPENSANDO');

-- Un renglón por cada cambio de estado, escrito en la misma sentencia que el cambio. Explica por qué una orden
-- terminó como terminó (por ejemplo RESERVA_NO_VIGENTE o PAGO_RECHAZADO:FONDOS_INSUFICIENTES).
CREATE TABLE ordenes.saga_pasos (
    id             bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    orden_id       uuid        NOT NULL REFERENCES ordenes.ordenes (orden_id),
    desde          text        NOT NULL,
    hacia          text        NOT NULL,
    motivo         text        NOT NULL,
    ocurrido_en    timestamptz NOT NULL,
    correlation_id text                               -- el de la petición o el evento que provocó el paso
);

CREATE INDEX saga_pasos_por_orden ON ordenes.saga_pasos (orden_id, id);
