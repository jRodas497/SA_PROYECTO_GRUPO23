#!/bin/sh
# Copia los pagos y su Outbox del origen al destino, en una sola transacción. Reemplaza lo que haya en el destino, así
# que se puede ensayar; pero se niega si ahí hay algo que el origen no tiene, porque borraría cobros ya hechos.
set -eu

for nombre in CORTE_ORIGEN_HOST CORTE_ORIGEN_BASE CORTE_ORIGEN_USUARIO CORTE_ORIGEN_CONTRASENA \
        CORTE_DESTINO_HOST CORTE_DESTINO_BASE CORTE_DESTINO_USUARIO CORTE_DESTINO_CONTRASENA; do
    if eval "[ -z \"\${$nombre:-}\" ]"; then
        echo "falta la variable $nombre" >&2
        exit 2
    fi
done

echo "origen:  host=$CORTE_ORIGEN_HOST base=$CORTE_ORIGEN_BASE"
echo "destino: host=$CORTE_DESTINO_HOST base=$CORTE_DESTINO_BASE"

trabajo=$(mktemp -d)
trap 'rm -rf "$trabajo"' EXIT

# Un solo volcado, para que las dos tablas salgan del mismo momento
PGHOST="$CORTE_ORIGEN_HOST" PGPORT="${CORTE_ORIGEN_PUERTO:-5432}" PGDATABASE="$CORTE_ORIGEN_BASE" \
    PGUSER="$CORTE_ORIGEN_USUARIO" PGPASSWORD="$CORTE_ORIGEN_CONTRASENA" \
    pg_dump --data-only --no-owner --no-privileges --table=pagos.pagos --table=pagos.outbox --file="$trabajo/datos.sql"

cat > "$trabajo/antes.sql" <<'SQL'
LOCK TABLE pagos.pagos, pagos.outbox IN ACCESS EXCLUSIVE MODE;
CREATE TEMP TABLE pagos_de_antes ON COMMIT DROP AS SELECT pago_id, actualizado_en FROM pagos.pagos;
TRUNCATE pagos.pagos, pagos.outbox;
SQL

# El volcado deja el search_path vacío: aquí todo va con su esquema
cat > "$trabajo/despues.sql" <<'SQL'
DO $$
DECLARE
    sobran bigint;
BEGIN
    SELECT count(*) INTO sobran FROM pg_temp.pagos_de_antes a LEFT JOIN pagos.pagos p USING (pago_id)
     WHERE p.pago_id IS NULL OR p.actualizado_en < a.actualizado_en;
    IF sobran > 0 THEN
        RAISE EXCEPTION 'el destino tiene % pagos que el origen no conoce o no tiene al día; no se copió nada', sobran;
    END IF;
END
$$;
SQL

PGHOST="$CORTE_DESTINO_HOST" PGPORT="${CORTE_DESTINO_PUERTO:-5432}" PGDATABASE="$CORTE_DESTINO_BASE" \
    PGUSER="$CORTE_DESTINO_USUARIO" PGPASSWORD="$CORTE_DESTINO_CONTRASENA" \
    psql --no-psqlrc --quiet --set=ON_ERROR_STOP=1 --single-transaction \
    --file="$trabajo/antes.sql" --file="$trabajo/datos.sql" --file="$trabajo/despues.sql" > /dev/null

echo "copia terminada; falta comprobar la equivalencia"
