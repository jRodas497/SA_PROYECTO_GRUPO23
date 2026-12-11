-- Recintos donde se realizan los eventos
CREATE TABLE catalogo.lugar (
    id uuid PRIMARY KEY,
    nombre text NOT NULL
);

-- Divisiones de cada lugar
CREATE TABLE catalogo.zona (
    id uuid PRIMARY KEY,
    lugar_id uuid NOT NULL REFERENCES catalogo.lugar (id),
    nombre text NOT NULL,
    UNIQUE (lugar_id, nombre),
    UNIQUE (id, lugar_id)
);

-- Eventos programados en un lugar
CREATE TABLE catalogo.evento (
    id uuid PRIMARY KEY,
    lugar_id uuid NOT NULL REFERENCES catalogo.lugar (id),
    nombre text NOT NULL,
    fecha timestamptz NOT NULL
);

-- Precio de cada zona en cada evento, en la unidad menor de la moneda
CREATE TABLE catalogo.precio_evento_zona (
    evento_id uuid NOT NULL REFERENCES catalogo.evento (id),
    zona_id uuid NOT NULL REFERENCES catalogo.zona (id),
    moneda varchar(3) NOT NULL,
    centavos bigint NOT NULL CHECK (centavos >= 0),
    PRIMARY KEY (evento_id, zona_id)
);

-- Puestos físicos de cada lugar, con la zona restringida al mismo lugar
CREATE TABLE catalogo.asiento (
    id uuid PRIMARY KEY,
    lugar_id uuid NOT NULL REFERENCES catalogo.lugar (id),
    zona_id uuid NOT NULL,
    seccion text NOT NULL,
    fila text NOT NULL,
    numero integer NOT NULL CHECK (numero > 0),
    UNIQUE (lugar_id, zona_id, seccion, fila, numero),
    FOREIGN KEY (zona_id, lugar_id) REFERENCES catalogo.zona (id, lugar_id)
);
