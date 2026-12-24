-- Contexto de traza (W3C traceparent) de la petición CrearOrden. El cobro lo pide una tarea programada, fuera de esa
-- petición; con esta fila la tarea reabre la traza y el cobro, la confirmación y el boleto quedan en la misma compra.
--
-- Va en su propia tabla para no cambiar las columnas de ordenes.ordenes. Una orden sin fila aquí se trabaja igual, con
-- una traza nueva. La fila se va con la orden.
CREATE TABLE ordenes.trazas_de_orden (
    orden_id    uuid PRIMARY KEY REFERENCES ordenes.ordenes (orden_id) ON DELETE CASCADE,
    traceparent text NOT NULL
);
