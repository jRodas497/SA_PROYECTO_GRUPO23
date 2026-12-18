-- Asientos del evento de una corrida de la venta flash, en la base de Inventario (solo en un entorno de prueba).
-- Copia la distribución de la Final del Campeonato con los 1,000 asientos DISPONIBLE, sin tocar los de otros eventos.
-- Variable de psql: evento (el mismo UUID de crear_evento_catalogo.sql).
INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)
SELECT :'evento'::uuid::text, asiento_id, zona_id, seccion, fila, numero
  FROM inventario.asientos_evento
 WHERE evento_id = '96c49eac-1aa8-4494-b853-af2c516d5aad';
