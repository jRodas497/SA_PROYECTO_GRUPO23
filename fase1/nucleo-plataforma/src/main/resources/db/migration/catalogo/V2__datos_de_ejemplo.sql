-- Lugar de ejemplo
INSERT INTO catalogo.lugar (id, nombre) VALUES
    ('cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb', 'Estadio Central');

-- Zonas del lugar de ejemplo
INSERT INTO catalogo.zona (id, lugar_id, nombre) VALUES
    ('b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d', 'cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb', 'Palco'),
    ('f1e2ab8e-4a3f-4821-8e59-a8c7c0d1aaa7', 'cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb', 'Platea'),
    ('c090b8f3-9ffa-49c1-a14f-b0172a3f3d96', 'cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb', 'General');

-- Eventos de ejemplo, con la hora de Guatemala
INSERT INTO catalogo.evento (id, lugar_id, nombre, fecha) VALUES
    ('28034012-fc1d-45dd-b034-1b324758f0dc', 'cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb',
        'Concierto de Apertura', '2027-02-13 20:00:00-06'),
    ('723300cc-f860-46f3-a9d1-5ea9b7984ad2', 'cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb',
        'Clásico Nacional', '2027-03-20 17:00:00-06'),
    ('1c23c8a2-4555-4afe-84c0-bfdba7d0b67f', 'cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb',
        'Festival de Verano', '2027-04-17 15:00:00-06');

-- Precios por evento y zona, en centavos de quetzal
INSERT INTO catalogo.precio_evento_zona (evento_id, zona_id, moneda, centavos) VALUES
    ('28034012-fc1d-45dd-b034-1b324758f0dc', 'b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d', 'GTQ', 80000),
    ('28034012-fc1d-45dd-b034-1b324758f0dc', 'f1e2ab8e-4a3f-4821-8e59-a8c7c0d1aaa7', 'GTQ', 35000),
    ('28034012-fc1d-45dd-b034-1b324758f0dc', 'c090b8f3-9ffa-49c1-a14f-b0172a3f3d96', 'GTQ', 12000),
    ('723300cc-f860-46f3-a9d1-5ea9b7984ad2', 'b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d', 'GTQ', 60000),
    ('723300cc-f860-46f3-a9d1-5ea9b7984ad2', 'f1e2ab8e-4a3f-4821-8e59-a8c7c0d1aaa7', 'GTQ', 25000),
    ('723300cc-f860-46f3-a9d1-5ea9b7984ad2', 'c090b8f3-9ffa-49c1-a14f-b0172a3f3d96', 'GTQ', 9000),
    ('1c23c8a2-4555-4afe-84c0-bfdba7d0b67f', 'b4cf1ed4-aeee-4b03-97cb-c73f8cc9e09d', 'GTQ', 70000),
    ('1c23c8a2-4555-4afe-84c0-bfdba7d0b67f', 'f1e2ab8e-4a3f-4821-8e59-a8c7c0d1aaa7', 'GTQ', 30000),
    ('1c23c8a2-4555-4afe-84c0-bfdba7d0b67f', 'c090b8f3-9ffa-49c1-a14f-b0172a3f3d96', 'GTQ', 15000);

-- Asientos de cada zona, con un id derivado de su ubicación
INSERT INTO catalogo.asiento (id, lugar_id, zona_id, seccion, fila, numero)
SELECT md5(concat_ws('|', z.lugar_id, z.id, d.seccion, f.fila, n.numero))::uuid,
       z.lugar_id, z.id, d.seccion, f.fila::text, n.numero
FROM (VALUES ('Palco', 'P', 2, 6), ('Platea', 'A', 3, 10), ('General', 'G', 2, 15))
         AS d (zona, seccion, filas, por_fila)
JOIN catalogo.zona z
    ON z.nombre = d.zona AND z.lugar_id = 'cdf47bb8-b55d-4c8f-ab28-d89cc3ac85eb'
CROSS JOIN LATERAL generate_series(1, d.filas) AS f (fila)
CROSS JOIN LATERAL generate_series(1, d.por_fila) AS n (numero);
