-- Se corre igual en origen y destino; las dos salidas tienen que ser idénticas
SET TIME ZONE 'UTC';

-- Conteo y dinero por estado, para saber dónde está una diferencia
SELECT estado, moneda, count(*) AS pagos, sum(monto_centavos) AS centavos FROM pagos.pagos GROUP BY 1, 2 ORDER BY 1, 2;
SELECT topico, count(*) AS eventos FROM pagos.outbox GROUP BY 1 ORDER BY 1;

-- Huella de cada tabla, que compara fila por fila
SELECT md5(string_agg(p::text, '|' ORDER BY p.pago_id)) AS huella_pagos FROM pagos.pagos p;

-- De los eventos se compara el contenido y no si ya se enviaron: el monolito sigue enviando los suyos durante el corte
SELECT md5(string_agg(ROW(id, tipo_evento, topico, clave, payload, correlation_id, creado_en)::text, '|' ORDER BY id))
    AS huella_eventos FROM pagos.outbox;
