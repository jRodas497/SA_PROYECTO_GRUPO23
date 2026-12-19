#!/bin/sh
# Revisa los charts de la fase con la etiqueta del commit: lint estricto y render (T12). Corre en el contenedor helm.
# Uso: ETIQUETA=<sha12> infra/jenkins/revisar-charts.sh   Termina con 1 si algún chart falla.
set -eu
: "${ETIQUETA:?falta ETIQUETA}"
cd "$(dirname "$0")/../../charts"
for chart in monolito inventario pagos fachada; do
    espacio=aplicacion
    [ "$chart" = fachada ] && espacio=plataforma
    echo "== $chart"
    helm dependency build "$chart" >/dev/null
    helm lint "$chart" --strict --set imagen.tag="$ETIQUETA"
    helm template "$chart" "$chart" -n "$espacio" --set imagen.tag="$ETIQUETA" \
        --api-versions monitoring.coreos.com/v1 >/dev/null
done
