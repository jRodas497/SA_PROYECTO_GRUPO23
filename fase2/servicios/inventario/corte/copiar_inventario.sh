#!/bin/sh
# Copia los datos de las tres tablas de Inventario del origen al destino en una sola transacción
set -eu

# Único argumento admitido: --vaciar, que reemplaza los datos del destino
case "$#:${1:-}" in
    0:) vaciar=no ;;
    1:--vaciar) vaciar=si ;;
    *) echo "uso: $0 [--vaciar]" >&2; exit 2 ;;
esac

# Variables obligatorias de las dos conexiones
for nombre in CORTE_ORIGEN_HOST CORTE_ORIGEN_BASE CORTE_ORIGEN_USUARIO CORTE_ORIGEN_CONTRASENA \
        CORTE_DESTINO_HOST CORTE_DESTINO_BASE CORTE_DESTINO_USUARIO CORTE_DESTINO_CONTRASENA; do
    eval "valor=\${$nombre:-}"
    if [ -z "$valor" ]; then
        echo "falta la variable $nombre" >&2
        exit 2
    fi
done
unset valor

# Aviso de las bases que se van a usar, sin usuarios ni contraseñas
echo "origen:  host=$CORTE_ORIGEN_HOST base=$CORTE_ORIGEN_BASE"
echo "destino: host=$CORTE_DESTINO_HOST base=$CORTE_DESTINO_BASE"

# Vaciar el destino exige repetir el nombre de su base
if [ "$vaciar" = si ]; then
    if [ "${CORTE_CONFIRMAR_VACIAR:-}" != "$CORTE_DESTINO_BASE" ]; then
        echo "--vaciar exige que CORTE_CONFIRMAR_VACIAR valga lo mismo que CORTE_DESTINO_BASE" >&2
        exit 2
    fi
    echo "se reemplazarán los datos de las tres tablas del destino"
fi

# Ejecuta un comando de PostgreSQL contra el origen, con la conexión en variables y no en los argumentos
en_origen() {
    PGHOST="$CORTE_ORIGEN_HOST" PGPORT="${CORTE_ORIGEN_PUERTO:-5432}" PGDATABASE="$CORTE_ORIGEN_BASE" \
        PGUSER="$CORTE_ORIGEN_USUARIO" PGPASSWORD="$CORTE_ORIGEN_CONTRASENA" "$@"
}

# Ejecuta un comando de PostgreSQL contra el destino, del mismo modo
en_destino() {
    PGHOST="$CORTE_DESTINO_HOST" PGPORT="${CORTE_DESTINO_PUERTO:-5432}" PGDATABASE="$CORTE_DESTINO_BASE" \
        PGUSER="$CORTE_DESTINO_USUARIO" PGPASSWORD="$CORTE_DESTINO_CONTRASENA" "$@"
}

# Carpeta temporal para el volcado, que se borra al salir
trabajo=$(mktemp -d)
trap 'rm -rf "$trabajo"' EXIT

# Un solo volcado de datos, para que las tres tablas salgan del mismo momento
en_origen pg_dump --format=custom --data-only --no-owner --no-privileges \
    --table=inventario.asientos_evento --table=inventario.reservas --table=inventario.outbox \
    --file="$trabajo/inventario.dump"

# Un archivo SQL por tabla, para cargarlas en el orden que piden las llaves foráneas
for tabla in asientos_evento reservas outbox; do
    pg_restore --data-only --schema=inventario --table="$tabla" --file="$trabajo/$tabla.sql" \
        "$trabajo/inventario.dump"
    if ! grep -q "^COPY inventario.$tabla " "$trabajo/$tabla.sql"; then
        echo "el volcado no trae los datos de inventario.$tabla" >&2
        exit 1
    fi
done

# Primer paso de la transacción: vaciar el destino o comprobar que ya está vacío
if [ "$vaciar" = si ]; then
    cat > "$trabajo/preparar.sql" <<'SQL'
TRUNCATE inventario.asientos_evento, inventario.reservas, inventario.outbox;
SQL
else
    cat > "$trabajo/preparar.sql" <<'SQL'
LOCK TABLE inventario.asientos_evento, inventario.reservas, inventario.outbox IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM inventario.asientos_evento)
            OR EXISTS (SELECT 1 FROM inventario.reservas)
            OR EXISTS (SELECT 1 FROM inventario.outbox) THEN
        RAISE EXCEPTION 'las tablas de destino no están vacías; no se copia sin --vaciar';
    END IF;
END
$$;
SQL
fi

# Carga completa o nada
en_destino psql --no-psqlrc --quiet --set=ON_ERROR_STOP=1 --single-transaction \
    --file="$trabajo/preparar.sql" \
    --file="$trabajo/asientos_evento.sql" \
    --file="$trabajo/reservas.sql" \
    --file="$trabajo/outbox.sql" > /dev/null

echo "copia terminada; falta comprobar la equivalencia"
