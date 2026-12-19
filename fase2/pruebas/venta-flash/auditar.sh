#!/usr/bin/env bash
# Auditoría de un evento después de una venta: cuenta en las bases de Inventario, del monolito y de Pagos. Solo lee.
# Uso: EVENTO_ID=<uuid> pruebas/venta-flash/auditar.sh [en-curso]
#   sin argumentos  escribe las cuentas como "clave: valor"; las auditorías de los dueños salen como número de filas
#   en-curso        escribe solo cuántas compras siguen a medio camino; la auditoría vale cuando da 0
# En el clúster hay que definir ENTORNO=cluster (ver entorno.sh).
set -euo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
cd "$FASE"
# shellcheck source=entorno.sh
source pruebas/venta-flash/entorno.sh
[[ "${EVENTO_ID:-}" =~ ^[0-9a-f-]{36}$ ]] || no_se_puede "EVENTO_ID debe ser un UUID"

en_curso() {
    en_base "$BASE_MONOLITO" <<<"SELECT count(*) FROM ordenes.ordenes WHERE evento_id = '$EVENTO_ID'
        AND estado IN ('PENDIENTE_PAGO', 'PAGO_APROBADO', 'CONFIRMANDO_ASIENTO', 'PENDIENTE_BOLETO', 'COMPENSANDO')"
}

if [ "${1:-}" = en-curso ]; then
    en_curso
    exit
fi

TEMPORAL=$(mktemp -d)
trap 'rm -rf "$TEMPORAL"' EXIT

en_base "$BASE_INVENTARIO" <<SQL
SELECT format(E'capacidad: %s\nvendidos: %s\nreservados: %s\ndisponibles: %s', count(*),
              count(*) FILTER (WHERE estado = 'VENDIDO'), count(*) FILTER (WHERE estado = 'RESERVADO'),
              count(*) FILTER (WHERE estado = 'DISPONIBLE'))
  FROM inventario.asientos_evento WHERE evento_id = '$EVENTO_ID';
SELECT format(E'reservas_creadas: %s\ncompradores_distintos: %s', count(*), count(DISTINCT comprador_id))
  FROM inventario.reservas WHERE evento_id = '$EVENTO_ID';
SELECT 'asientos_con_dos_duenos: ' || count(*)
  FROM (SELECT asiento_id FROM inventario.reservas WHERE evento_id = '$EVENTO_ID' AND estado IN ('ACTIVA', 'CONFIRMADA')
         GROUP BY asiento_id HAVING count(*) > 1) AS repetidos;
SQL

echo "ordenes_completadas: $(en_base "$BASE_MONOLITO" <<<"SELECT count(*) FROM ordenes.ordenes WHERE evento_id = '$EVENTO_ID' AND estado = 'COMPLETADA'")"
echo "ordenes_en_curso: $(en_curso)"
echo "boletos: $(en_base "$BASE_MONOLITO" <<<"SELECT count(*) FROM notificaciones.boletos WHERE evento_id = '$EVENTO_ID'")"

# Todas las órdenes del evento y no solo las completadas: así también se ve un cobro que se quedó sin boleto
{
    echo "SELECT 'cobros_aprobados: ' || count(*) FROM pagos.pagos WHERE estado = 'APROBADO' AND orden_id IN (NULL"
    en_base "$BASE_MONOLITO" <<<"SELECT ',''' || orden_id || '''' FROM ordenes.ordenes WHERE evento_id = '$EVENTO_ID'"
    echo ")"
} >"$TEMPORAL/cobros.sql"
en_base "$BASE_PAGOS" <"$TEMPORAL/cobros.sql"

# Las auditorías de los dueños devuelven una fila por problema y terminan con 0 aunque encuentren alguno
en_base "$BASE_INVENTARIO" <servicios/inventario/auditoria/auditoria_sobreventa.sql >"$TEMPORAL/inventario.txt"
{
    echo "SET auditoria.evento_id = '$EVENTO_ID'; SET auditoria.capacidad = '1000';"
    cat monolito/auditoria/auditoria_ordenes.sql
} | en_base "$BASE_MONOLITO" >"$TEMPORAL/ordenes.txt"
echo "auditoria_inventario: $(wc -l <"$TEMPORAL/inventario.txt")"
echo "auditoria_ordenes: $(wc -l <"$TEMPORAL/ordenes.txt")"
cat "$TEMPORAL/inventario.txt" "$TEMPORAL/ordenes.txt" >&2

# Lo vendido según Inventario y según Órdenes tiene que ser la misma lista
en_base "$BASE_INVENTARIO" <<<"SELECT orden_id, reserva_id, asiento_id FROM inventario.reservas
    WHERE evento_id = '$EVENTO_ID' AND estado = 'CONFIRMADA' ORDER BY orden_id" >"$TEMPORAL/segun_inventario.txt"
en_base "$BASE_MONOLITO" <<<"SELECT orden_id, reserva_id, asiento_id FROM ordenes.ordenes
    WHERE evento_id = '$EVENTO_ID' AND estado IN ('PENDIENTE_BOLETO', 'COMPLETADA') ORDER BY orden_id" >"$TEMPORAL/segun_ordenes.txt"
echo "diferencias_inventario_ordenes: $(diff "$TEMPORAL/segun_inventario.txt" "$TEMPORAL/segun_ordenes.txt" | grep -c '^[<>]' || true)"
