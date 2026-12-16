-- Auditoría de Órdenes: solo lee, pide auditoria.evento_id y auditoria.capacidad y no devuelve filas si todo está bien

-- Parámetros de la corrida, leídos siempre: si uno falta o está vacío, la consulta falla
WITH parametros AS MATERIALIZED (
    SELECT current_setting('auditoria.evento_id')::uuid::text AS evento_id,
           current_setting('auditoria.capacidad')::int AS capacidad
)

-- El evento pedido tiene más órdenes vendidas que asientos
SELECT 'SOBRE_CAPACIDAD' AS problema, p.evento_id, NULL::text AS asiento_id,
       'vendidas ' || v.vendidas || ' de ' || p.capacidad AS detalle
  FROM parametros p
 CROSS JOIN LATERAL (SELECT count(*) AS vendidas
                       FROM ordenes.ordenes o
                      WHERE o.evento_id = p.evento_id
                        AND o.estado IN ('PENDIENTE_BOLETO', 'COMPLETADA')) AS v
 WHERE v.vendidas > p.capacidad

-- Un asiento vendido a más de una orden, en cualquier evento
UNION ALL
SELECT 'DOS_ORDENES_VENDIDAS', evento_id, asiento_id,
       'órdenes ' || string_agg(orden_id::text, ', ' ORDER BY orden_id::text)
  FROM ordenes.ordenes
 WHERE estado IN ('PENDIENTE_BOLETO', 'COMPLETADA')
 GROUP BY evento_id, asiento_id
HAVING count(*) > 1

-- Una reserva usada por más de una orden
UNION ALL
SELECT 'RESERVA_REPETIDA', evento_id, asiento_id, 'reserva ' || reserva_id || ' en la orden ' || orden_id
  FROM (SELECT evento_id, asiento_id, reserva_id, orden_id, count(*) OVER (PARTITION BY reserva_id) AS veces
          FROM ordenes.ordenes) AS todas
 WHERE veces > 1

-- Una orden completada sin boleto
UNION ALL
SELECT 'COMPLETADA_SIN_BOLETO', evento_id, asiento_id, 'orden ' || orden_id
  FROM ordenes.ordenes
 WHERE estado = 'COMPLETADA' AND boleto_id IS NULL

 ORDER BY problema, evento_id, asiento_id
