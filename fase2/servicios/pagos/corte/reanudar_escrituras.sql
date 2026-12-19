-- Se corre en la base de origen: quita la pausa

DROP TRIGGER IF EXISTS pausa_del_corte ON pagos.pagos;
DROP FUNCTION IF EXISTS pagos.rechazar_escrituras_del_corte();
