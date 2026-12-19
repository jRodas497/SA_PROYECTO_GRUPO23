#!/usr/bin/env bash
# Prueba de drain de un worker durante una compra (T24, enunciado §3 "Prueba de nodo").
# Guarda la evidencia en docs/evidencias/drain/<corrida>/: ubicación de pods antes, durante y después, réplicas listas
# muestreadas cada 2 s, eventos, estado de Kafka, salida de la carga de compras y de la auditoría de cero sobreventa.
#
# Uso: pruebas/drain/drenar_worker.sh <nodo-worker>
# Variables opcionales:
#   CARGA_CMD       comando de compras que corre durante el drain (por ejemplo el k6 de T13 o pruebas/flujo/flujo_compra.py).
#                   Si falta, la prueba solo demuestra disponibilidad de las réplicas, no ventas: se indica en el resultado.
#   AUDITORIA_CMD   comando de verificación de cero sobreventa (T07); su salida va a la evidencia.
#   OBSERVAR        segundos de observación después del drain (por defecto 90).
#   ESPERA_DRAIN    segundos entre el inicio de la carga y el drain (por defecto 10). La venta flash abre unos 56 s
#                   después de arrancar: con ESPERA_DRAIN=60 el drain cae en plena ráfaga de compras.
#   SIN_UNCORDON=1  deja el nodo cordonado al terminar (por defecto se devuelve al servicio).
# Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar. Solo en el entorno de prueba autorizado.
set -uo pipefail

FASE=$(cd "$(dirname "$0")/../.." && pwd)
NODO=${1:-}
OBSERVAR=${OBSERVAR:-90}
CORRIDA="drain-$(date -u +%Y%m%dT%H%M%SZ)"
DIR_EV=${EVIDENCIA:-$FASE/docs/evidencias/drain/$CORRIDA}
FALLAS=0

no_se_puede() { echo "NO SE PUEDE EJECUTAR: $1" >&2; exit 2; }
[ -n "$NODO" ] || no_se_puede "falta el nombre del worker (kubectl get nodes)"
kubectl get node "$NODO" >/dev/null 2>&1 || no_se_puede "no existe el nodo $NODO"
[ -z "$(kubectl get node "$NODO" -o jsonpath='{.metadata.labels.node-role\.kubernetes\.io/control-plane}' 2>/dev/null)" ] \
    || no_se_puede "$NODO es el nodo de control; la prueba es sobre un worker"
if [ "$(kubectl get node "$NODO" -o jsonpath='{.metadata.labels.ticketera\.io/datos}')" = si ]; then
    no_se_puede "$NODO es el nodo de datos: drenarlo detiene PostgreSQL (límite documentado en ADR-010)"
fi

mkdir -p "$DIR_EV"
exec > >(tee "$DIR_EV/resumen.txt") 2>&1

# Cargas de trabajo que deben seguir con al menos una réplica lista en todo momento
CARGAS=(aplicacion/deployment/monolito aplicacion/deployment/inventario aplicacion/deployment/pagos
        plataforma/deployment/fachada plataforma/deployment/keycloak plataforma/deployment/schema-registry)

foto() {
    local nombre=$1
    {
        echo "# $(date -u +%FT%TZ)"
        kubectl get nodes -o wide
        echo
        kubectl get pods -A -o wide --field-selector=metadata.namespace!=kube-system \
            | grep -E '^(NAMESPACE|aplicacion|datos|plataforma|observabilidad)'
        echo
        kubectl get hpa,pdb -A 2>/dev/null | grep -E '^(NAMESPACE|aplicacion|plataforma)'
    } > "$DIR_EV/$nombre.txt" 2>&1
}

listas() {
    local ns=${1%%/*} recurso=${1#*/}
    kubectl -n "$ns" get "$recurso" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true
}

muestrear() {
    while :; do
        local linea fila
        linea="$(date -u +%T)"
        for c in "${CARGAS[@]}"; do
            kubectl -n "${c%%/*}" get "${c#*/}" >/dev/null 2>&1 || continue
            fila=$(listas "$c")
            linea="$linea ${c##*/}=${fila:-0}"
        done
        linea="$linea pending=$(kubectl get pods -A --field-selector=status.phase=Pending --no-headers 2>/dev/null | wc -l)"
        echo "$linea"
        sleep 2
    done
}

devolver_nodo() {
    if [ "${SIN_UNCORDON:-0}" != 1 ]; then
        kubectl uncordon "$NODO" >/dev/null 2>&1 && echo "Nodo $NODO devuelto al servicio (uncordon)"
    fi
}

echo "Prueba de drain $CORRIDA sobre $NODO"
echo "Commit: $(git -C "$FASE" rev-parse --short=12 HEAD 2>/dev/null || echo desconocido)"
echo

echo "== Antes"
foto 1-antes
presentes=()
for c in "${CARGAS[@]}"; do
    if kubectl -n "${c%%/*}" get "${c#*/}" >/dev/null 2>&1; then
        presentes+=("$c")
        n=$(listas "$c")
        echo "  ${c##*/}: ${n:-0} réplicas listas"
        [ "${n:-0}" -ge 2 ] || echo "  AVISO: ${c##*/} tiene menos de 2 réplicas listas antes del drain"
    else
        echo "  ${c##*/}: no desplegado (se omite)"
    fi
done
CARGAS=("${presentes[@]}")
echo "  pods en $NODO: $(kubectl get pods -A --field-selector=spec.nodeName="$NODO" --no-headers | wc -l)"

trap devolver_nodo EXIT
muestrear > "$DIR_EV/replicas-listas.txt" &
MUESTREO=$!

if [ -n "${CARGA_CMD:-}" ]; then
    echo "== Carga de compras: $CARGA_CMD"
    bash -c "$CARGA_CMD" > "$DIR_EV/carga.txt" 2>&1 &
    CARGA=$!
    sleep "${ESPERA_DRAIN:-10}"
fi

echo "== Drain de $NODO"
inicio=$(date +%s)
kubectl drain "$NODO" --ignore-daemonsets --delete-emptydir-data --timeout=600s > "$DIR_EV/drain.txt" 2>&1
codigo_drain=$?
echo "  kubectl drain terminó con código $codigo_drain en $(( $(date +%s) - inicio )) s"
[ "$codigo_drain" -eq 0 ] || { echo "FALLA drain no completó (ver drain.txt)"; FALLAS=$((FALLAS + 1)); }
foto 2-despues-del-drain

echo "== Observación ($OBSERVAR s)"
sleep "$OBSERVAR"
foto 3-observacion
kubectl get events -A --sort-by=.lastTimestamp 2>/dev/null | grep -E 'aplicacion|datos|plataforma' | tail -80 > "$DIR_EV/eventos.txt"
broker=$(kubectl -n plataforma get pods -l strimzi.io/pool-name=doble --field-selector=status.phase=Running \
    -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
if [ -n "$broker" ]; then
    kubectl -n plataforma exec "$broker" -c kafka -- bin/kafka-topics.sh --bootstrap-server localhost:9092 \
        --describe --under-min-isr-partitions > "$DIR_EV/kafka-bajo-min-isr.txt" 2>&1
    bajo=$(grep -c Partition "$DIR_EV/kafka-bajo-min-isr.txt")
    echo "  particiones de Kafka por debajo de min.insync.replicas: $bajo"
    [ "$bajo" -eq 0 ] || { echo "FALLA Kafka no puede aceptar escrituras en $bajo particiones"; FALLAS=$((FALLAS + 1)); }
fi

if [ -n "${CARGA_CMD:-}" ]; then
    wait "$CARGA"
    codigo_carga=$?
    echo "  la carga de compras terminó con código $codigo_carga (salida en carga.txt)"
    [ "$codigo_carga" -eq 0 ] || { echo "FALLA la carga de compras falló"; FALLAS=$((FALLAS + 1)); }
fi
kill "$MUESTREO" 2>/dev/null; wait "$MUESTREO" 2>/dev/null

echo "== Disponibilidad durante el drain"
for c in "${CARGAS[@]}"; do
    nombre=${c##*/}
    minimo=$(grep -o "$nombre=[0-9]*" "$DIR_EV/replicas-listas.txt" | cut -d= -f2 | sort -n | head -1)
    echo "  $nombre: mínimo de réplicas listas observado = ${minimo:-sin datos}"
    [ "${minimo:-0}" -ge 1 ] || { echo "FALLA $nombre se quedó sin réplicas listas"; FALLAS=$((FALLAS + 1)); }
done

if [ -n "${AUDITORIA_CMD:-}" ]; then
    echo "== Auditoría de cero sobreventa: $AUDITORIA_CMD"
    if bash -c "$AUDITORIA_CMD" > "$DIR_EV/auditoria.txt" 2>&1; then
        echo "  PASA (ver auditoria.txt)"
    else
        echo "FALLA auditoría (ver auditoria.txt)"; FALLAS=$((FALLAS + 1))
    fi
fi

echo "== Recuperación"
devolver_nodo
trap - EXIT
sleep 60
foto 4-recuperacion
echo "  pods Pending tras el uncordon: $(kubectl get pods -A --field-selector=status.phase=Pending --no-headers 2>/dev/null | wc -l)"

echo
[ -n "${CARGA_CMD:-}" ] || echo "NOTA: sin CARGA_CMD esta corrida prueba disponibilidad, no ventas durante el drain"
[ -n "${AUDITORIA_CMD:-}" ] || echo "NOTA: sin AUDITORIA_CMD esta corrida no verifica cero sobreventa"
if [ "$FALLAS" -eq 0 ]; then echo "RESULTADO: PASA"; echo "Evidencia: ${DIR_EV#"$FASE"/}"; exit 0; fi
echo "RESULTADO: FALLA ($FALLAS comprobaciones)"
exit 1
