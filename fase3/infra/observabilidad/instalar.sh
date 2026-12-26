#!/usr/bin/env bash
# instalar.sh instala o actualiza el stack de observabilidad en el namespace observabilidad; es idempotente
# Uso: fase3/infra/observabilidad/instalar.sh [--rotar] [archivo.env]   (por defecto observabilidad.env, fuera de Git)
# Si existen, también aplica reglas/, alertmanager/ y dashboards/ de esta carpeta.
# shellcheck disable=SC1090,SC1091
set -euo pipefail

# DIR es la carpeta de este script
DIR=$(cd "$(dirname "$0")" && pwd)
# RAIZ es la raíz del repositorio
RAIZ=$(cd "$DIR/../../.." && pwd)
. "$DIR/versiones.env"
# NS es el namespace del stack, que crea la plataforma
NS=observabilidad
# FASE2 es la observabilidad de la Fase 2: PodMonitor de Kafka y dashboards ticketera-negocio y ticketera-tecnico
FASE2=$RAIZ/fase2/infra/observabilidad
# REPO_PROMETHEUS, REPO_GRAFANA, REPO_OTEL y REPO_JAEGER son los repositorios públicos de los charts
REPO_PROMETHEUS=https://prometheus-community.github.io/helm-charts
REPO_GRAFANA=https://grafana.github.io/helm-charts
REPO_OTEL=https://open-telemetry.github.io/opentelemetry-helm-charts
REPO_JAEGER=https://jaegertracing.github.io/helm-charts
# SMTP_POR_DEFECTO es el servidor de correo con STARTTLS que se usa si el archivo no indica otro
SMTP_POR_DEFECTO=smtp.gmail.com:587
# ROTAR indica si se reemplazan los Secrets que ya existen
ROTAR=no

# requisitos comprueba que estén kubectl y helm
requisitos() {
    command -v kubectl >/dev/null || { echo "Falta kubectl" >&2; exit 2; }
    command -v helm >/dev/null || { echo "Falta helm" >&2; exit 2; }
}

# cargar lee las variables del archivo de la instalación sin mostrarlas
cargar() {
    if [ ! -f "$1" ]; then
        echo "No existe $1: copiar observabilidad.env.ejemplo y completarlo (ver README.md)" >&2
        exit 2
    fi
    set -a
    . "$1"
    set +a
}

# comprobar falla si una variable falta o no tiene la forma esperada; no muestra su valor
comprobar() {
    local variable=$1 patron=$2
    if [ -z "${!variable:-}" ]; then
        echo "Falta $variable en el archivo de la instalación" >&2
        exit 2
    fi
    if ! [[ ${!variable} =~ $patron ]]; then
        echo "$variable no tiene la forma esperada (ver la plantilla .env.ejemplo)" >&2
        exit 2
    fi
}

# con_correo indica si esta carpeta trae la configuración de Alertmanager por correo
con_correo() {
    [ -f "$DIR/alertmanager/alertmanager.yaml" ]
}

# validar revisa todos los datos antes de tocar el clúster
validar() {
    GRAFANA_ADMIN_USUARIO=${GRAFANA_ADMIN_USUARIO:-admin}
    comprobar GRAFANA_ADMIN_USUARIO '^[A-Za-z0-9._-]+$'
    comprobar GRAFANA_ADMIN_CONTRASENA '^[^[:space:]]+$'
    if con_correo; then
        CORREO_SMTP=${CORREO_SMTP:-$SMTP_POR_DEFECTO}
        CORREO_CONTRASENA_APLICACION=${CORREO_CONTRASENA_APLICACION:-}
        CORREO_CONTRASENA_APLICACION=${CORREO_CONTRASENA_APLICACION// /}
        comprobar CORREO_SMTP '^[A-Za-z0-9.-]+:[0-9]+$'
        comprobar CORREO_REMITENTE '^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$'
        comprobar CORREO_CONTRASENA_APLICACION '^[^[:space:]]+$'
        comprobar CORREO_DESTINATARIOS '^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}(,[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})*$'
    fi
}

# b64 codifica un valor para un Secret
b64() {
    printf '%s' "$1" | base64 -w0
}

# existe indica si un Secret ya está en observabilidad
existe() {
    kubectl -n "$NS" get secret "$1" >/dev/null 2>&1
}

# secreto crea un Secret con el valor de cada variable o archivo; sin --rotar conserva el que ya existe
# Cada par es clave=VARIABLE o clave=@archivo
secreto() {
    local nombre=$1 forzar=$2 par origen valor datos=""
    shift 2
    if [ "$ROTAR" = no ] && [ "$forzar" = no ] && existe "$nombre"; then
        echo "  $NS/$nombre ya existe: se conserva"
        return
    fi
    for par in "$@"; do
        origen=${par#*=}
        if [ "${origen:0:1}" = "@" ]; then
            valor=$(cat "${origen:1}")
        else
            valor=${!origen}
        fi
        datos+="  ${par%%=*}: $(b64 "$valor")"$'\n'
    done
    printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: %s\n  namespace: %s\n  labels:\n    app.kubernetes.io/part-of: ticketera\ntype: Opaque\ndata:\n%s' \
        "$nombre" "$NS" "$datos" | kubectl apply -f - >/dev/null
    echo "  $NS/$nombre aplicado"
}

# correo arma la configuración de Alertmanager con los datos del archivo y la guarda en dos Secrets
correo() {
    local plantilla=$DIR/alertmanager/alertmanager.yaml destino=$1/alertmanager.yaml
    sed -e "s|__CORREO_SMTP__|$CORREO_SMTP|g" -e "s|__CORREO_REMITENTE__|$CORREO_REMITENTE|g" \
        -e "s|__CORREO_DESTINATARIOS__|$CORREO_DESTINATARIOS|g" "$plantilla" >"$destino"
    secreto alertmanager-correo no contrasena=CORREO_CONTRASENA_APLICACION
    secreto alertmanager-ticketera si alertmanager.yaml="@$destino" ticketera.tmpl="@$DIR/alertmanager/ticketera.tmpl"
}

# chart instala o actualiza un release con su versión fija y espera a que quede listo
chart() {
    local release=$1 nombre=$2 repo=$3 version=$4
    shift 4
    echo "Chart $nombre $version (release $release)"
    helm upgrade --install "$release" "$nombre" --repo "$repo" --version "$version" -n "$NS" "$@" \
        --wait --timeout 10m --history-max 10
}

# opcional aplica una carpeta de esta instalación con kustomize si la carpeta existe
opcional() {
    local carpeta=$DIR/$1
    if [ -f "$carpeta/kustomization.yaml" ]; then
        echo "$2 ($1/)"
        kubectl apply -k "$carpeta"
    else
        echo "Sin $1/: se omite"
    fi
}

# principal valida los datos y aplica Secrets, charts, datasources, monitores, reglas y dashboards, en ese orden
principal() {
    if [ "${1:-}" = "--rotar" ]; then
        ROTAR=si
        shift
    fi
    requisitos
    cargar "${1:-$DIR/observabilidad.env}"
    validar
    kubectl get namespace "$NS" >/dev/null

    TEMPORAL=$(mktemp -d)
    trap 'rm -rf "$TEMPORAL"' EXIT

    echo "Secrets"
    secreto grafana-admin no admin-user=GRAFANA_ADMIN_USUARIO admin-password=GRAFANA_ADMIN_CONTRASENA
    local extra=()
    if con_correo; then
        correo "$TEMPORAL"
        extra=(-f "$DIR/alertmanager/valores.yaml")
    fi

    chart monitoreo kube-prometheus-stack "$REPO_PROMETHEUS" "$KUBE_PROMETHEUS_STACK" \
        -f "$DIR/valores/kube-prometheus-stack.yaml" "${extra[@]}"
    if [ "$ROTAR" = si ]; then
        kubectl -n "$NS" rollout restart deployment/monitoreo-grafana
    fi

    echo "Datasources de Grafana"
    kubectl apply -f "$DIR/grafana/datasources.yaml"

    chart loki loki "$REPO_GRAFANA" "$LOKI" -f "$DIR/valores/loki.yaml"
    echo "Configuración de Alloy"
    kubectl -n "$NS" create configmap alloy-config --from-file=config.alloy="$DIR/alloy/config.alloy" \
        --dry-run=client -o yaml | kubectl apply -f -
    chart alloy alloy "$REPO_GRAFANA" "$ALLOY" -f "$DIR/valores/alloy.yaml"
    chart jaeger jaeger "$REPO_JAEGER" "$JAEGER" -f "$DIR/valores/jaeger.yaml"
    chart otel-collector opentelemetry-collector "$REPO_OTEL" "$OTEL_COLLECTOR" -f "$DIR/valores/otel-collector.yaml"

    echo "PodMonitor de Kafka y dashboards de la Fase 2"
    kubectl apply -f "$FASE2/podmonitor-kafka.yaml"
    kubectl apply -k "$FASE2/dashboards"
    opcional reglas "Reglas de grabación y alertas"
    opcional dashboards "Dashboards de la Fase 3"

    cat <<'FIN'
Listo. Para entrar:
  kubectl -n observabilidad port-forward svc/monitoreo-grafana 3000:80
  kubectl -n observabilidad port-forward svc/monitoreo-kube-prometheus-prometheus 9090:9090
  kubectl -n observabilidad port-forward svc/jaeger 16686:16686
Si los servicios se desplegaron antes que este stack, falta su ServiceMonitor: volver a correr el pipeline (ver README.md).
FIN
}

principal "$@"
