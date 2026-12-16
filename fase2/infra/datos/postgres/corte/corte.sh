#!/bin/sh
# Quita o devuelve al rol monolito el acceso a un esquema extraído de la base ticketera (escritor único después del corte).
# Uso: corte.sh <inventario|pagos> <revocar|restaurar|estado>
#   revocar    el esquema y todos sus objetos pasan al administrador; el monolito ya no puede leer ni escribir.
#              Los datos se conservan intactos para auditar o para un rollback.
#   restaurar  devuelve el esquema y sus objetos al monolito (rollback de permisos).
#   estado     muestra el dueño y los privilegios efectivos del monolito.
# Se conecta con PGHOST/PGPORT/PGUSER/PGPASSWORD del administrador, a la base ticketera.
# En el clúster: kubectl -n datos exec -i postgres-0 -- sh -s inventario revocar < infra/datos/postgres/corte/corte.sh
#
# Importante: restaurar permisos no revierte datos. Si el servicio extraído ya escribió en su base, volver al
# monolito exige primero copiar esas filas de regreso (procedimiento de T03 / T11).
set -eu

esquema=${1:-}
accion=${2:-}
case "$esquema" in inventario|pagos) ;; *) echo "esquema debe ser inventario o pagos" >&2; exit 2 ;; esac
case "$accion" in revocar|restaurar|estado) ;; *) echo "acción debe ser revocar, restaurar o estado" >&2; exit 2 ;; esac

# Dentro del pod se usa el usuario del contenedor; fuera, las variables PG* del administrador
export PGDATABASE=ticketera
if [ -z "${PGUSER:-}" ] && [ -n "${POSTGRES_USER:-}" ]; then
    export PGUSER="$POSTGRES_USER"
fi

estado() {
    psql -X -v ON_ERROR_STOP=1 -v esquema="$esquema" <<'SQL'
SELECT n.nspname AS esquema,
       pg_get_userbyid(n.nspowner) AS dueno,
       has_schema_privilege('monolito', n.nspname, 'USAGE') AS monolito_usage,
       (SELECT count(*) FROM pg_class c WHERE c.relnamespace = n.oid AND c.relkind IN ('r', 'p')) AS tablas,
       (SELECT count(*) FROM pg_class c WHERE c.relnamespace = n.oid AND c.relkind IN ('r', 'p')
           AND pg_get_userbyid(c.relowner) = 'monolito') AS tablas_del_monolito
  FROM pg_namespace n WHERE n.nspname = :'esquema';
SQL
}

if [ "$accion" = estado ]; then
    estado
    exit 0
fi

if [ "$accion" = revocar ]; then
    destino=$(psql -X -A -t -c 'SELECT current_user')
else
    destino=monolito
fi

# Todo en una transacción: o el esquema cambia de dueño completo o no cambia nada
psql -X -v ON_ERROR_STOP=1 -v esquema="$esquema" -v destino="$destino" <<'SQL'
BEGIN;
SELECT set_config('ticketera.esquema', :'esquema', true), set_config('ticketera.destino', :'destino', true);

DO $$
DECLARE
    v_esquema text := current_setting('ticketera.esquema');
    v_destino text := current_setting('ticketera.destino');
    r record;
BEGIN
    IF NOT EXISTS (SELECT FROM pg_namespace WHERE nspname = v_esquema) THEN
        RAISE EXCEPTION 'no existe el esquema %', v_esquema;
    END IF;
    EXECUTE format('ALTER SCHEMA %I OWNER TO %I', v_esquema, v_destino);
    -- Tablas, vistas y tablas foráneas; las secuencias de columnas identity o serial cambian con su tabla
    FOR r IN
        SELECT c.relname, c.relkind FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = v_esquema AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
    LOOP
        EXECUTE format('ALTER %s %I.%I OWNER TO %I',
            CASE r.relkind WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW' WHEN 'f' THEN 'FOREIGN TABLE' ELSE 'TABLE' END,
            v_esquema, r.relname, v_destino);
    END LOOP;
    -- Secuencias sueltas, que no pertenecen a ninguna columna
    FOR r IN
        SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = v_esquema AND c.relkind = 'S'
           AND NOT EXISTS (SELECT FROM pg_depend d WHERE d.objid = c.oid AND d.deptype IN ('a', 'i'))
    LOOP
        EXECUTE format('ALTER SEQUENCE %I.%I OWNER TO %I', v_esquema, r.relname, v_destino);
    END LOOP;
    FOR r IN
        SELECT p.oid::regprocedure AS firma FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
         WHERE n.nspname = v_esquema
    LOOP
        EXECUTE format('ALTER ROUTINE %s OWNER TO %I', r.firma, v_destino);
    END LOOP;
    IF v_destino <> 'monolito' THEN
        -- Sin dueño ni privilegios heredados: el monolito queda fuera del esquema
        EXECUTE format('REVOKE ALL ON SCHEMA %I FROM monolito, PUBLIC', v_esquema);
        EXECUTE format('REVOKE ALL ON ALL TABLES IN SCHEMA %I FROM monolito, PUBLIC', v_esquema);
        EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA %I FROM monolito, PUBLIC', v_esquema);
        EXECUTE format('REVOKE ALL ON ALL ROUTINES IN SCHEMA %I FROM monolito, PUBLIC', v_esquema);
    END IF;
END
$$;
COMMIT;
SQL

echo "Acción '$accion' aplicada al esquema $esquema de la base ticketera:"
estado
