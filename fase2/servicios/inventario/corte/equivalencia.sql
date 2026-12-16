-- Se corre igual en origen y destino; las dos salidas tienen que ser idénticas
SET TIME ZONE 'UTC';

-- Conteos por estado, para saber dónde está una diferencia
SELECT evento_id, estado, count(*) FROM inventario.asientos_evento GROUP BY 1, 2 ORDER BY 1, 2;
SELECT estado, count(*) FROM inventario.reservas GROUP BY 1 ORDER BY 1;
SELECT publicado_en IS NULL AS pendiente, count(*) FROM inventario.outbox GROUP BY 1 ORDER BY 1;

-- Sumas por tabla, que comparan fila por fila
SELECT md5(string_agg(a::text, '|' ORDER BY a.evento_id, a.asiento_id)) FROM inventario.asientos_evento a;
SELECT md5(string_agg(r::text, '|' ORDER BY r.reserva_id)) FROM inventario.reservas r;
SELECT md5(string_agg(o::text, '|' ORDER BY o.id)) FROM inventario.outbox o;
