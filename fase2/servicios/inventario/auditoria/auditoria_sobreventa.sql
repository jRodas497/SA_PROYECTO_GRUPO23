-- Auditoría de sobreventa en Inventario: solo lee y no devuelve filas si todo está bien

-- Un asiento con más de una reserva activa o confirmada
SELECT 'DOS_RESERVAS_VIVAS' AS problema, evento_id, asiento_id,
       'reservas ' || string_agg(reserva_id::text, ', ' ORDER BY reserva_id::text) AS detalle
  FROM inventario.reservas
 WHERE estado IN ('ACTIVA', 'CONFIRMADA')
 GROUP BY evento_id, asiento_id
HAVING count(*) > 1

-- Un asiento vendido sin una reserva confirmada de ese mismo asiento
UNION ALL
SELECT 'VENDIDO_SIN_CONFIRMADA', a.evento_id, a.asiento_id, 'apunta a la reserva ' || a.reserva_id
  FROM inventario.asientos_evento a
 WHERE a.estado = 'VENDIDO'
   AND NOT EXISTS (SELECT 1 FROM inventario.reservas r
                    WHERE r.reserva_id = a.reserva_id AND r.evento_id = a.evento_id
                      AND r.asiento_id = a.asiento_id AND r.estado = 'CONFIRMADA')

-- Un asiento reservado sin una reserva activa de ese mismo asiento
UNION ALL
SELECT 'RESERVADO_SIN_ACTIVA', a.evento_id, a.asiento_id, 'apunta a la reserva ' || a.reserva_id
  FROM inventario.asientos_evento a
 WHERE a.estado = 'RESERVADO'
   AND NOT EXISTS (SELECT 1 FROM inventario.reservas r
                    WHERE r.reserva_id = a.reserva_id AND r.evento_id = a.evento_id
                      AND r.asiento_id = a.asiento_id AND r.estado = 'ACTIVA')

-- Una reserva confirmada cuyo asiento no está vendido a ella
UNION ALL
SELECT 'CONFIRMADA_SIN_VENDIDO', r.evento_id, r.asiento_id, 'reserva ' || r.reserva_id
  FROM inventario.reservas r
 WHERE r.estado = 'CONFIRMADA'
   AND NOT EXISTS (SELECT 1 FROM inventario.asientos_evento a
                    WHERE a.evento_id = r.evento_id AND a.asiento_id = r.asiento_id
                      AND a.reserva_id = r.reserva_id AND a.estado = 'VENDIDO')

-- Una reserva activa cuyo asiento no está reservado para ella
UNION ALL
SELECT 'ACTIVA_SIN_RESERVADO', r.evento_id, r.asiento_id, 'reserva ' || r.reserva_id
  FROM inventario.reservas r
 WHERE r.estado = 'ACTIVA'
   AND NOT EXISTS (SELECT 1 FROM inventario.asientos_evento a
                    WHERE a.evento_id = r.evento_id AND a.asiento_id = r.asiento_id
                      AND a.reserva_id = r.reserva_id AND a.estado = 'RESERVADO')

-- Una orden repetida en más de una reserva confirmada
UNION ALL
SELECT 'ORDEN_REPETIDA', evento_id, asiento_id, 'orden ' || orden_id
  FROM (SELECT evento_id, asiento_id, orden_id, count(*) OVER (PARTITION BY orden_id) AS veces
          FROM inventario.reservas
         WHERE estado = 'CONFIRMADA') AS confirmadas
 WHERE veces > 1

 ORDER BY problema, evento_id, asiento_id
