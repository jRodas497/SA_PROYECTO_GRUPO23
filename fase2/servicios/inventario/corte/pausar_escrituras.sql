-- Se corre en la base de origen: impide escribir en los asientos y las reservas mientras dura el corte

-- Función que rechaza la escritura
CREATE OR REPLACE FUNCTION inventario.rechazar_escrituras_del_corte() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'las escrituras de % están pausadas por el corte', TG_TABLE_NAME;
END
$$;

-- Disparadores en las dos tablas; la outbox queda fuera para que el publicador pueda seguir marcando sus filas
CREATE OR REPLACE TRIGGER pausa_del_corte
    BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON inventario.asientos_evento
    FOR EACH STATEMENT EXECUTE FUNCTION inventario.rechazar_escrituras_del_corte();

CREATE OR REPLACE TRIGGER pausa_del_corte
    BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON inventario.reservas
    FOR EACH STATEMENT EXECUTE FUNCTION inventario.rechazar_escrituras_del_corte();
