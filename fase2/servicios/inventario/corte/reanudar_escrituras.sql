-- Se corre en la base de origen: quita los disparadores de la pausa y su función

DROP TRIGGER IF EXISTS pausa_del_corte ON inventario.asientos_evento;
DROP TRIGGER IF EXISTS pausa_del_corte ON inventario.reservas;
DROP FUNCTION IF EXISTS inventario.rechazar_escrituras_del_corte();
