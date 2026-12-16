-- Tabla de prueba dentro del esquema del módulo
CREATE TABLE elemento (
    id integer PRIMARY KEY,
    nombre text NOT NULL
);

-- Fila inicial para comprobar que la migración se aplicó
INSERT INTO elemento (id, nombre) VALUES (1, 'inicial');
