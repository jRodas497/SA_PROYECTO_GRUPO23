-- Lugar de la final
INSERT INTO catalogo.lugar (id, nombre) VALUES
    ('b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e', 'Estadio Mayor');

-- Zonas del lugar de la final
INSERT INTO catalogo.zona (id, lugar_id, nombre) VALUES
    ('cf845a3c-a1fc-4388-b6ee-f1381dcbd19e', 'b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e', 'Palco'),
    ('e5a6e690-6293-4eaf-a541-2699ade21a24', 'b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e', 'Platea'),
    ('15616211-1cc7-4445-81ad-073b0d836b6a', 'b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e', 'General');

-- Evento de la final, con la hora de Guatemala
INSERT INTO catalogo.evento (id, lugar_id, nombre, fecha) VALUES
    ('96c49eac-1aa8-4494-b853-af2c516d5aad', 'b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e',
        'Final del Campeonato', '2027-05-15 20:00:00-06');

-- Precios por zona, en centavos de quetzal
INSERT INTO catalogo.precio_evento_zona (evento_id, zona_id, moneda, centavos) VALUES
    ('96c49eac-1aa8-4494-b853-af2c516d5aad', 'cf845a3c-a1fc-4388-b6ee-f1381dcbd19e', 'GTQ', 70000),
    ('96c49eac-1aa8-4494-b853-af2c516d5aad', 'e5a6e690-6293-4eaf-a541-2699ade21a24', 'GTQ', 30000),
    ('96c49eac-1aa8-4494-b853-af2c516d5aad', '15616211-1cc7-4445-81ad-073b0d836b6a', 'GTQ', 12000);

-- Mil asientos, con un id derivado de su ubicación
INSERT INTO catalogo.asiento (id, lugar_id, zona_id, seccion, fila, numero)
SELECT md5(concat_ws('|', z.lugar_id, z.id, d.seccion, f.fila, n.numero))::uuid,
       z.lugar_id, z.id, d.seccion, f.fila::text, n.numero
FROM (VALUES ('Palco', 'P', 10, 10), ('Platea', 'A', 15, 20), ('General', 'G', 20, 30))
         AS d (zona, seccion, filas, por_fila)
JOIN catalogo.zona z
    ON z.nombre = d.zona AND z.lugar_id = 'b3a7bbe2-6dea-4a5e-b4c9-b53dc850618e'
CROSS JOIN LATERAL generate_series(1, d.filas) AS f (fila)
CROSS JOIN LATERAL generate_series(1, d.por_fila) AS n (numero);
