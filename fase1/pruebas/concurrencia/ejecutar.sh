#!/usr/bin/env bash
# Prueba oficial de cero sobreventa: lanza la ráfaga con k6, revisa el estado durable en PostgreSQL y guarda la evidencia.
# Uso: pruebas/concurrencia/ejecutar.sh [ASIENTO_ID]
# Requiere la infraestructura de Compose y el monolito arriba. Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar.
set -euo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
EVENTO_ID=${EVENTO_ID:-28034012-fc1d-45dd-b034-1b324758f0dc}
SOLICITUDES=${SOLICITUDES:-200}
GRPC_DIRECCION=${GRPC_DIRECCION:-127.0.0.1:19090}
IMAGEN_K6=${IMAGEN_K6:-grafana/k6:1.3.0}
CORRIDA="rafaga-$(date -u +%Y%m%dT%H%M%SZ)"
EVIDENCIA=${EVIDENCIA:-$FASE/docs/evidencias/concurrencia/$CORRIDA}

cd "$FASE"

# sql ejecuta una consulta en el PostgreSQL de Compose y devuelve solo los valores
sql() {
    docker compose exec -T postgres sh -c 'psql -X -A -t -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "$1"' sh "$1"
}

no_se_puede() {
    echo "NO SE PUEDE EJECUTAR: $1" >&2
    exit 2
}

[[ "$EVENTO_ID" =~ ^[0-9A-Za-z-]+$ ]] || no_se_puede "EVENTO_ID tiene caracteres no permitidos"
[ "$(sql "SELECT to_regclass('inventario.asientos_evento') IS NOT NULL")" = "t" ] \
    || no_se_puede "no existe inventario.asientos_evento: falta integrar el módulo de Inventario"

ASIENTO_ID=${1:-$(sql "SELECT asiento_id FROM inventario.asientos_evento WHERE evento_id = '$EVENTO_ID' AND estado = 'DISPONIBLE' ORDER BY asiento_id LIMIT 1")}
[ -n "$ASIENTO_ID" ] || no_se_puede "el evento $EVENTO_ID no tiene asientos DISPONIBLE: el monolito los siembra al arrancar; revise su registro (operacion=sembrarAsientos) o use pruebas/sembrar_asientos.sh"
[[ "$ASIENTO_ID" =~ ^[0-9A-Za-z-]+$ ]] || no_se_puede "ASIENTO_ID tiene caracteres no permitidos"

FILTRO="evento_id = '$EVENTO_ID' AND asiento_id = '$ASIENTO_ID'"
[ "$(sql "SELECT estado FROM inventario.asientos_evento WHERE $FILTRO")" = "DISPONIBLE" ] \
    || no_se_puede "el asiento $ASIENTO_ID no está DISPONIBLE; use otro"

TEMPORAL=$(mktemp -d)
trap 'rm -rf "$TEMPORAL"' EXIT
./scripts/token_usuario.py comprador1 --guardar "$TEMPORAL/token" >/dev/null

mkdir -p "$EVIDENCIA"
{
    echo "corrida:      $CORRIDA"
    echo "commit:       $(git rev-parse --short HEAD 2>/dev/null || echo desconocido)$(git diff --quiet 2>/dev/null || echo ' con cambios sin commit')"
    echo "comando:      pruebas/concurrencia/ejecutar.sh $ASIENTO_ID"
    echo "herramienta:  $IMAGEN_K6"
    echo "solicitudes:  $SOLICITUDES simultáneas, una por usuario virtual, cada una con su request_id"
    echo "usuario:      comprador1 (JWT de Keycloak; el token no se guarda)"
    echo "destino:      $GRPC_DIRECCION"
    echo "evento:       $EVENTO_ID"
    echo "asiento:      $ASIENTO_ID"
} | tee "$EVIDENCIA/parametros.txt"

# El token pasa por el entorno y no por la línea de comandos
resultado_k6=0
TOKEN=$(cat "$TEMPORAL/token") EVENTO_ID=$EVENTO_ID ASIENTO_ID=$ASIENTO_ID CORRIDA=$CORRIDA \
SOLICITUDES=$SOLICITUDES GRPC_DIRECCION=$GRPC_DIRECCION \
docker run --rm -i --network host \
    -e TOKEN -e EVENTO_ID -e ASIENTO_ID -e CORRIDA -e SOLICITUDES -e GRPC_DIRECCION \
    -v "$FASE/proto:/proto:ro" -v "$FASE/pruebas/concurrencia:/prueba:ro" \
    "$IMAGEN_K6" run --no-color /prueba/reservar_asiento.k6.js >"$EVIDENCIA/k6.txt" 2>&1 || resultado_k6=$?
grep -E "ganadora|reservas_exitosas|rechazos_asiento|respuestas_inesperadas|grpc_req_duration" "$EVIDENCIA/k6.txt" || true

asiento=$(sql "SELECT estado FROM inventario.asientos_evento WHERE $FILTRO")
vivas=$(sql "SELECT count(*) FROM inventario.reservas WHERE $FILTRO AND estado IN ('ACTIVA','CONFIRMADA')")
nuevas=$(sql "SELECT count(*) FROM inventario.reservas WHERE $FILTRO AND request_id LIKE '$CORRIDA-%'")
eventos=$(sql "SELECT count(*) FROM inventario.outbox WHERE tipo_evento = 'ReservaCreada' AND payload->>'reservaId' IN (SELECT reserva_id::text FROM inventario.reservas WHERE $FILTRO AND request_id LIKE '$CORRIDA-%')")
{
    echo "estado del asiento:                 $asiento      (esperado RESERVADO)"
    echo "reservas vivas del asiento:         $vivas              (esperado 1)"
    echo "reservas creadas por esta corrida:  $nuevas              (esperado 1)"
    echo "ReservaCreada en la Outbox:         $eventos              (esperado 1)"
} | tee "$EVIDENCIA/base_de_datos.txt"

if [ "$resultado_k6" = 0 ] && [ "$asiento" = RESERVADO ] && [ "$vivas" = 1 ] && [ "$nuevas" = 1 ] && [ "$eventos" = 1 ]; then
    echo "RESULTADO: PASA" | tee "$EVIDENCIA/resultado.txt"
else
    echo "RESULTADO: FALLA (k6 terminó con $resultado_k6)" | tee "$EVIDENCIA/resultado.txt"
    exit 1
fi
echo "Evidencia en $EVIDENCIA"
