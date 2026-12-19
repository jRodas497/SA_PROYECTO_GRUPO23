-- Se corre en la base de origen: nadie puede cobrar, revertir ni aprobar pagos mientras dura el corte.
-- CREATE TRIGGER espera a que terminen los cobros que ya empezaron, así que al volver no queda ninguno a medias.

CREATE OR REPLACE FUNCTION pagos.rechazar_escrituras_del_corte() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'las escrituras de % están pausadas por el corte', TG_TABLE_NAME;
END
$$;

-- La Outbox queda fuera: el monolito todavía tiene que marcar los eventos que envía
CREATE OR REPLACE TRIGGER pausa_del_corte
    BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON pagos.pagos
    FOR EACH STATEMENT EXECUTE FUNCTION pagos.rechazar_escrituras_del_corte();
