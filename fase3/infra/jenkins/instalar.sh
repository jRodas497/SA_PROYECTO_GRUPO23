#!/usr/bin/env bash
# instalar.sh instala o actualiza Jenkins en plataforma, el namespace ci y el trabajo multibranch de la Fase 3; es idempotente
# Uso: fase3/infra/jenkins/instalar.sh [--rotar] [archivo.env]   (por defecto fase3/infra/jenkins/jenkins.env, fuera de Git)
# shellcheck disable=SC1090,SC1091
set -euo pipefail

# DIR es la carpeta de este script
DIR=$(cd "$(dirname "$0")" && pwd)
# RAIZ es la raíz del repositorio
RAIZ=$(cd "$DIR/../../.." && pwd)
. "$DIR/carpeta-servicios.env"
# CHART_VERSION es la versión fijada del chart oficial de Jenkins
CHART_VERSION=5.15.18
# RBAC_JENKINS es el RBAC de la Fase 2 para la cuenta jenkins: pods de despliegue y permisos de Helm
RBAC_JENKINS=$RAIZ/$CARPETA_SERVICIOS/infra/k8s/rbac-jenkins.yaml
# AGENTE_DESPLIEGUE es el pod de despliegue de la Fase 2, que se usa sin cambios
AGENTE_DESPLIEGUE=$RAIZ/$CARPETA_SERVICIOS/infra/jenkins/agente-despliegue.yaml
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
        echo "No existe $1: copiar jenkins.env.ejemplo y completarlo (ver README.md)" >&2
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
        echo "$variable no tiene la forma esperada (ver jenkins.env.ejemplo)" >&2
        exit 2
    fi
}

# validar revisa los datos de la instalación y las credenciales antes de tocar el clúster
validar() {
    comprobar REGISTRO_IMAGENES '^[a-z0-9-]+-docker\.pkg\.dev/[a-z0-9.:-]+/[a-z0-9-]+$'
    comprobar CUENTA_SERVICIO '^[a-z0-9-]+@[a-z0-9.:-]+\.iam\.gserviceaccount\.com$'
    comprobar AUDIENCIA '^//iam\.googleapis\.com/projects/[0-9]+/locations/global/workloadIdentityPools/[a-z0-9-]+/providers/[a-z0-9-]+$'
    comprobar REPOSITORIO_GIT '^https://[A-Za-z0-9./_-]+$'
    comprobar JENKINS_GITHUB_USUARIO '^[A-Za-z0-9-]+$'
    comprobar JENKINS_GITHUB_TOKEN '^[^[:space:]]+$'
    JENKINS_ADMIN_USUARIO=${JENKINS_ADMIN_USUARIO:-admin}
    comprobar JENKINS_ADMIN_USUARIO '^[A-Za-z0-9._-]+$'
    comprobar JENKINS_ADMIN_CONTRASENA '^[^[:space:]]+$'
}

# b64 codifica un valor para un Secret
b64() {
    printf '%s' "$1" | base64 -w0
}

# existe indica si un Secret ya está en plataforma
existe() {
    kubectl -n plataforma get secret "$1" >/dev/null 2>&1
}

# secreto crea un Secret con el valor de cada variable; sin --rotar conserva el que ya existe
secreto() {
    local nombre=$1 par variable datos=""
    shift
    if [ "$ROTAR" = no ] && existe "$nombre"; then
        echo "  plataforma/$nombre ya existe: se conserva"
        return
    fi
    for par in "$@"; do
        variable=${par#*=}
        datos+="  ${par%%=*}: $(b64 "${!variable}")"$'\n'
    done
    printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: %s\n  namespace: plataforma\ntype: Opaque\ndata:\n%s' \
        "$nombre" "$datos" | kubectl apply -f - >/dev/null
    echo "  plataforma/$nombre aplicado"
}

# ajustes escribe los valores de esta instalación en un archivo temporal para helm
ajustes() {
    printf 'ajustes:\n  registro: "%s"\n  cuenta: "%s"\n  audiencia: "%s"\n  repositorio: "%s"\n' \
        "$REGISTRO_IMAGENES" "$CUENTA_SERVICIO" "$AUDIENCIA" "$REPOSITORIO_GIT" >"$1"
}

# principal aplica namespaces, permisos, Secrets y el chart, en ese orden
principal() {
    if [ "${1:-}" = "--rotar" ]; then
        ROTAR=si
        shift
    fi
    requisitos
    cargar "${1:-$DIR/jenkins.env}"
    validar
    kubectl get namespace plataforma aplicacion >/dev/null

    echo "Cuenta jenkins y permisos de despliegue ($CARPETA_SERVICIOS/infra/k8s/rbac-jenkins.yaml)"
    kubectl apply -f "$RBAC_JENKINS"
    echo "Namespace ci, permisos, caché, cuota y red de los agentes"
    kubectl apply -f "$DIR/ci.yaml"

    echo "Secrets de Jenkins"
    secreto jenkins-admin jenkins-admin-user=JENKINS_ADMIN_USUARIO jenkins-admin-password=JENKINS_ADMIN_CONTRASENA
    secreto jenkins-credenciales github-usuario=JENKINS_GITHUB_USUARIO github-token=JENKINS_GITHUB_TOKEN

    echo "Chart de Jenkins $CHART_VERSION"
    TEMPORAL=$(mktemp -d)
    trap 'rm -rf "$TEMPORAL"' EXIT
    ajustes "$TEMPORAL/ajustes.yaml"
    helm upgrade --install jenkins jenkins --repo https://charts.jenkins.io --version "$CHART_VERSION" \
        -n plataforma -f "$DIR/valores.yaml" -f "$TEMPORAL/ajustes.yaml" \
        --set-file agentes.ci="$DIR/agente-ci.yaml" --set-file agentes.despliegue="$AGENTE_DESPLIEGUE" \
        --wait --timeout 10m
    if [ "$ROTAR" = si ]; then
        kubectl -n plataforma rollout restart statefulset/jenkins
        kubectl -n plataforma rollout status statefulset/jenkins --timeout=10m
    fi

    cat <<'FIN'
Listo. Para entrar:
  kubectl -n plataforma port-forward svc/jenkins 8080:8080    # y abrir http://localhost:8080
  Contraseña: kubectl -n plataforma get secret jenkins-admin -o jsonpath='{.data.jenkins-admin-password}' | base64 -d
FIN
}

principal "$@"
