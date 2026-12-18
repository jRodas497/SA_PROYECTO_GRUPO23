#!/usr/bin/env bash
# Muestrea cada 5 s las ventas de un evento y las réplicas de Inventario, hasta que lo detengan. Lo usa ejecutar.sh.
# Uso: EVENTO_ID=<uuid> pruebas/venta-flash/muestrear.sh ARCHIVO.csv
set -uo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
ARCHIVO=$(realpath "$1")
cd "$FASE" || exit 2
# shellcheck source=entorno.sh
source pruebas/venta-flash/entorno.sh

# replicas devuelve "deseadas,listas,uso de CPU sobre el request"; sin Kubernetes las tres columnas quedan vacías
replicas() {
    if [ "$ENTORNO" != cluster ]; then echo ",,"; return; fi
    local hpa listas
    hpa=$(kubectl -n aplicacion get hpa inventario -o \
        'jsonpath={.status.desiredReplicas},{.status.currentMetrics[0].resource.current.averageUtilization}' 2>/dev/null) || hpa=,
    listas=$(kubectl -n aplicacion get deploy inventario -o 'jsonpath={.status.readyReplicas}' 2>/dev/null)
    echo "${hpa%%,*},${listas:-0},${hpa#*,}"
}

echo "hora,vendidos,reservados,ordenes_en_curso,outbox_pendiente,replicas_deseadas,replicas_listas,cpu_pct" >"$ARCHIVO"
while :; do
    inicio=$(date +%s)
    asientos=$(en_base "$BASE_INVENTARIO" <<<"SELECT count(*) FILTER (WHERE estado = 'VENDIDO') || ',' ||
        count(*) FILTER (WHERE estado = 'RESERVADO') FROM inventario.asientos_evento WHERE evento_id = '$EVENTO_ID'")
    outbox_inventario=$(en_base "$BASE_INVENTARIO" <<<"SELECT count(*) FROM inventario.outbox WHERE publicado_en IS NULL")
    ordenes=$(en_base "$BASE_MONOLITO" <<<"SELECT count(*) FILTER (WHERE estado NOT IN
        ('COMPLETADA', 'RECHAZADA', 'EXPIRADA', 'COMPENSADA')) FROM ordenes.ordenes WHERE evento_id = '$EVENTO_ID'")
    outbox_monolito=$(en_base "$BASE_MONOLITO" <<<"SELECT (SELECT count(*) FROM ordenes.outbox WHERE publicado_en IS NULL)
        + (SELECT count(*) FROM notificaciones.outbox WHERE publicado_en IS NULL)")
    # Una muestra incompleta se descarta: es preferible un hueco a un dato inventado
    if [ -n "$asientos" ] && [ -n "$ordenes" ] && [ -n "$outbox_inventario" ] && [ -n "$outbox_monolito" ]; then
        echo "$inicio,$asientos,$ordenes,$((outbox_inventario + outbox_monolito)),$(replicas)" >>"$ARCHIVO"
    fi
    espera=$((inicio + 5 - $(date +%s)))
    [ "$espera" -le 0 ] || sleep "$espera"
done
