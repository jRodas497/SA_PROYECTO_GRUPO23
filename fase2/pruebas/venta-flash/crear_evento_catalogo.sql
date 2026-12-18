-- Evento propio de una corrida de la venta flash, en la base del monolito (solo en un entorno de prueba).
-- Copia el lugar y los precios de la Final del Campeonato; los asientos son del lugar, así que no hay que crearlos.
-- No borra nada: las corridas anteriores quedan completas y se pueden volver a auditar.
-- Variables de psql: evento (UUID nuevo) y corrida (nombre de la corrida).
BEGIN;

INSERT INTO catalogo.evento (id, lugar_id, nombre, fecha)
SELECT :'evento'::uuid, lugar_id, nombre || ' (prueba ' || :'corrida' || ')', fecha
  FROM catalogo.evento
 WHERE id = '96c49eac-1aa8-4494-b853-af2c516d5aad';

INSERT INTO catalogo.precio_evento_zona (evento_id, zona_id, moneda, centavos)
SELECT :'evento'::uuid, zona_id, moneda, centavos
  FROM catalogo.precio_evento_zona
 WHERE evento_id = '96c49eac-1aa8-4494-b853-af2c516d5aad';

COMMIT;
