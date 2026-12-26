#!/usr/bin/env bash
# validar.sh revisa sin clúster lo que instala instalar.sh: helm template de cada chart, kubeconform, suma de CPU,
# configuración de Alloy y del Collector, y lo que exista en reglas/, alertmanager/ y dashboards/
# Uso: fase3/infra/observabilidad/validar.sh   (CHARTS=<carpeta con los charts ya descargados> evita bajarlos)
# shellcheck disable=SC1091
set -euo pipefail

# DIR es la carpeta de este script
DIR=$(cd "$(dirname "$0")" && pwd)
. "$DIR/versiones.env"
# NODOS y WORKERS son los nodos del clúster de producción: node-exporter va en todos y Alloy solo en los workers
NODOS=${NODOS:-4}
WORKERS=${WORKERS:-3}
# LIMITE_CPU es el máximo de requests de CPU del stack, en milicores
LIMITE_CPU=${LIMITE_CPU:-500}
# IMAGEN_ALLOY, IMAGEN_COLLECTOR, IMAGEN_PROMETHEUS, IMAGEN_ALERTMANAGER e IMAGEN_KUBECONFORM son las herramientas en Docker
IMAGEN_ALLOY=docker.io/grafana/alloy:v1.23.0
IMAGEN_COLLECTOR=ghcr.io/open-telemetry/opentelemetry-collector-releases/opentelemetry-collector-k8s:0.167.0
IMAGEN_PROMETHEUS=quay.io/prometheus/prometheus:v3.17.0
IMAGEN_ALERTMANAGER=quay.io/prometheus/alertmanager:v0.35.1
IMAGEN_KUBECONFORM=ghcr.io/yannh/kubeconform:v0.7.0
# CATALOGO es el catálogo de esquemas de CRD que usa kubeconform para ServiceMonitor, PodMonitor y PrometheusRule
CATALOGO='https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json'

# fuente devuelve los argumentos de helm para un chart: la carpeta local si hay CHARTS, o el repositorio
fuente() {
    local nombre=$1 repo=$2 version=$3
    if [ -n "${CHARTS:-}" ]; then
        printf '%s\n' "$CHARTS/$nombre"
    else
        printf '%s\n' "$nombre" --repo "$repo" --version "$version"
    fi
}

# render arma los manifiestos de un release como los instala instalar.sh
render() {
    local release=$1 nombre=$2 repo=$3 version=$4 extra=()
    shift 4
    mapfile -t origen < <(fuente "$nombre" "$repo" "$version")
    if [ "$release" = monitoreo ] && [ -f "$DIR/alertmanager/valores.yaml" ]; then
        extra=(-f "$DIR/alertmanager/valores.yaml")
    fi
    helm template "$release" "${origen[@]}" -n observabilidad --api-versions monitoring.coreos.com/v1 \
        "$@" "${extra[@]}" >"$SALIDA/$release.yaml"
    echo "ok    helm template $release"
}

# charts renderiza los cinco releases
charts() {
    echo "== helm template"
    render monitoreo kube-prometheus-stack https://prometheus-community.github.io/helm-charts \
        "$KUBE_PROMETHEUS_STACK" -f "$DIR/valores/kube-prometheus-stack.yaml"
    render loki loki https://grafana.github.io/helm-charts "$LOKI" -f "$DIR/valores/loki.yaml"
    render alloy alloy https://grafana.github.io/helm-charts "$ALLOY" -f "$DIR/valores/alloy.yaml"
    render jaeger jaeger https://jaegertracing.github.io/helm-charts "$JAEGER" -f "$DIR/valores/jaeger.yaml"
    render otel-collector opentelemetry-collector https://open-telemetry.github.io/opentelemetry-helm-charts \
        "$OTEL_COLLECTOR" -f "$DIR/valores/otel-collector.yaml"
    cp "$DIR/grafana/datasources.yaml" "$SALIDA/datasources.yaml"
    if [ -d "$DIR/reglas" ]; then
        cp "$DIR"/reglas/*.reglas.yaml "$SALIDA/"
    fi
}

# esquemas valida todos los manifiestos con kubeconform y los esquemas de los CRD del catálogo
esquemas() {
    echo "== kubeconform"
    docker run --rm -v "$SALIDA:/m:ro" "$IMAGEN_KUBECONFORM" -strict -summary -kubernetes-version 1.34.0 \
        -schema-location default -schema-location "$CATALOGO" /m
}

# cpu suma los requests de CPU de todos los contenedores; los DaemonSet cuentan una vez por nodo donde corren
cpu() {
    echo "== Requests de CPU (límite ${LIMITE_CPU}m)"
    python3 -I "$DIR/pruebas/sumar_cpu.py" "$LIMITE_CPU" "$NODOS" "$WORKERS" "$SALIDA"/*.yaml
}

# alloy revisa la sintaxis y los componentes de config.alloy con el binario de Alloy
alloy() {
    echo "== Alloy"
    docker run --rm -v "$DIR/alloy:/c:ro" --entrypoint /bin/alloy "$IMAGEN_ALLOY" fmt /c/config.alloy >/dev/null
    docker run --rm -v "$DIR/alloy:/c:ro" -e NODE_NAME=nodo --entrypoint /bin/alloy "$IMAGEN_ALLOY" \
        validate /c/config.alloy
    echo "ok    alloy fmt y validate"
}

# collector extrae la configuración renderizada del Collector y la valida con su binario
collector() {
    echo "== Collector"
    python3 -I "$DIR/pruebas/extraer_configmap.py" "$SALIDA/otel-collector.yaml" relay >"$SALIDA/collector.yaml.txt"
    docker run --rm -v "$SALIDA:/c:ro" -e MY_POD_IP=127.0.0.1 "$IMAGEN_COLLECTOR" validate --config=/c/collector.yaml.txt
    echo "ok    otelcol validate"
}

# reglas corre promtool check y test si existe reglas/; las pruebas leen las reglas extraídas en ../reglas/
reglas() {
    if [ ! -d "$DIR/reglas" ]; then
        echo "Sin reglas/: se omite promtool"
        return
    fi
    echo "== promtool"
    local archivo
    mkdir -p "$SALIDA/promtool/reglas" "$SALIDA/promtool/pruebas"
    for archivo in "$DIR"/reglas/*.reglas.yaml; do
        python3 -I "$DIR/reglas/extraer.py" "$archivo" >"$SALIDA/promtool/reglas/$(basename "$archivo")"
    done
    cp "$DIR"/reglas/pruebas/*.yaml "$SALIDA/promtool/pruebas/"
    docker run --rm -v "$SALIDA/promtool:/s:ro" --entrypoint /bin/sh "$IMAGEN_PROMETHEUS" \
        -c 'promtool check rules /s/reglas/*.yaml && promtool test rules /s/pruebas/*.yaml'
}

# correo corre amtool check-config con datos de ejemplo si existe alertmanager/
correo() {
    if [ ! -f "$DIR/alertmanager/alertmanager.yaml" ]; then
        echo "Sin alertmanager/: se omite amtool"
        return
    fi
    echo "== amtool"
    mkdir -p "$SALIDA/am"
    sed -e 's|__CORREO_SMTP__|smtp.gmail.com:587|g' -e 's|__CORREO_REMITENTE__|remitente@ejemplo.invalid|g' \
        -e 's|__CORREO_DESTINATARIOS__|destino@ejemplo.invalid|g' \
        -e 's|/etc/alertmanager/config/|/am/|g' -e 's|/etc/alertmanager/secrets/alertmanager-correo/|/am/|g' \
        "$DIR/alertmanager/alertmanager.yaml" >"$SALIDA/am/alertmanager.yaml"
    cp "$DIR/alertmanager/ticketera.tmpl" "$SALIDA/am/"
    printf 'no-es-una-contrasena' >"$SALIDA/am/contrasena"
    docker run --rm -v "$SALIDA/am:/am:ro" --entrypoint /bin/amtool "$IMAGEN_ALERTMANAGER" \
        check-config /am/alertmanager.yaml
}

# tableros revisa con jq cada dashboard si existe dashboards/
tableros() {
    if [ ! -d "$DIR/dashboards" ]; then
        echo "Sin dashboards/: se omite jq"
        return
    fi
    echo "== Dashboards"
    local archivo
    for archivo in "$DIR"/dashboards/*.json; do
        jq -e '.uid and .title and (.panels | length > 0)' "$archivo" >/dev/null
        echo "ok    $(jq -r '.uid' "$archivo")    $(basename "$archivo")"
    done
    jq -s -e '[.[].uid] | length == (unique | length)' "$DIR"/dashboards/*.json >/dev/null
    echo "ok    UID sin repetir"
}

SALIDA=$(mktemp -d)
trap 'rm -rf "$SALIDA"' EXIT
chmod 755 "$SALIDA"
charts
esquemas
cpu
alloy
collector
reglas
correo
tableros
echo "Todo pasó"
