#!/usr/bin/env bash
# Preparación de pruebas: copia los asientos de un evento de Catálogo al inventario, todos DISPONIBLE.
# Uso: pruebas/sembrar_asientos.sh [EVENTO_ID]
#
# El monolito ya siembra el inventario en cada arranque (SemillaDeInventario, por el puerto InicializarAsientos).
# Este script queda como respaldo manual, por ejemplo para un evento que se agregue a Catálogo sin reiniciar el
# monolito. Hace lo mismo que ese puerto: INSERT ... ON CONFLICT DO NOTHING, así que repetirlo no duplica ni libera
# nada. Nunca cambia el estado de un asiento que ya existe.
# Códigos de salida: 0 listo, 2 no se puede ejecutar.
set -euo pipefail

FASE=$(cd "$(dirname "$0")/.." && pwd)
EVENTO_ID=${1:-${EVENTO_ID:-28034012-fc1d-45dd-b034-1b324758f0dc}}
cd "$FASE"

# sql ejecuta una consulta en el PostgreSQL de Compose y devuelve solo los valores
sql() {
    docker compose exec -T postgres sh -c 'psql -X -A -t -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "$1"' sh "$1"
}

no_se_puede() {
    echo "NO SE PUEDE EJECUTAR: $1" >&2
    exit 2
}

[[ "$EVENTO_ID" =~ ^[0-9a-f-]{36}$ ]] || no_se_puede "EVENTO_ID debe ser un UUID"
[ "$(sql "SELECT to_regclass('inventario.asientos_evento') IS NOT NULL")" = "t" ] \
    || no_se_puede "no existe inventario.asientos_evento: falta integrar el módulo de Inventario"
[ "$(sql "SELECT count(*) FROM catalogo.evento WHERE id = '$EVENTO_ID'")" = "1" ] \
    || no_se_puede "el evento $EVENTO_ID no existe en Catálogo"

nuevos=$(sql "WITH nuevos AS (
    INSERT INTO inventario.asientos_evento (evento_id, asiento_id, zona_id, seccion, fila, numero)
    SELECT e.id::text, a.id::text, a.zona_id::text, a.seccion, a.fila, a.numero
    FROM catalogo.evento e JOIN catalogo.asiento a ON a.lugar_id = e.lugar_id
    WHERE e.id = '$EVENTO_ID'
    ON CONFLICT (evento_id, asiento_id) DO NOTHING
    RETURNING 1)
SELECT count(*) FROM nuevos")
total=$(sql "SELECT count(*) FROM inventario.asientos_evento WHERE evento_id = '$EVENTO_ID'")
disponibles=$(sql "SELECT count(*) FROM inventario.asientos_evento WHERE evento_id = '$EVENTO_ID' AND estado = 'DISPONIBLE'")
echo "evento $EVENTO_ID: $nuevos asientos nuevos, $total en total, $disponibles DISPONIBLE"
